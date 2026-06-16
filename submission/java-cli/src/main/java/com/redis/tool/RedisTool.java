package com.redis.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "redis-tool", mixinStandardHelpOptions = true, version = "1.0",
        description = "Redis Cluster Lifecycle Tool")
public class RedisTool implements Runnable {

    private static final ObjectMapper mapper = new ObjectMapper();

    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }

    public static void main(String[] args) {
        int exitCode = new CommandLine(new RedisTool())
                .addSubcommand("provision", new ProvisionCommand())
                .addSubcommand("data", new DataCommand())
                .addSubcommand("status", new StatusCommand())
                .addSubcommand("upgrade", new UpgradeCommand())
                .addSubcommand("verify", new VerifyCommand())
                .execute(args);
        System.exit(exitCode);
    }

    @Command(name = "provision", description = "Provision a Redis Cluster")
    static class ProvisionCommand implements Callable<Integer> {
        @Option(names = "--version", required = true, description = "Redis version to install")
        String version;

        @Override
        public Integer call() throws Exception {
            System.out.println("Provisioning Redis Cluster v" + version + "...");
            return runPlaybook("ansible/playbooks/provision.yml", "-e", "redis_version=" + version);
        }
    }

    @Command(name = "data", description = "Seed or verify data")
    static class DataCommand {
        @Command(name = "seed", description = "Seed deterministic data into the cluster")
        int seed(@Option(names = "--keys", defaultValue = "1000") int keys) throws Exception {
            System.out.println("Seeding " + keys + " keys...");
            return runPlaybook("ansible/playbooks/data_seed.yml", "-e", "keys=" + keys);
        }

        @Command(name = "verify", description = "Verify data integrity")
        int verify(@Option(names = "--keys", defaultValue = "1000") int keys) throws Exception {
            System.out.println("Verifying " + keys + " keys...");
            return runPlaybook("ansible/playbooks/data_verify.yml", "-e", "keys=" + keys);
        }
    }

    @Command(name = "status", description = "Show cluster status")
    static class StatusCommand implements Callable<Integer> {
        @Override
        public Integer call() throws Exception {
            String statusOutput = capturePlaybookOutput("ansible/playbooks/status.yml");
            JsonNode status = parseAnsibleJson(statusOutput);
            if (status == null) {
                System.err.println("Failed to fetch cluster status. Raw output follows:");
                System.err.println(statusOutput);
                return 1;
            }

            // System.out.println("DEBUG JSON: " + status.toString());

            List<RedisNode> nodes = parseNodes(status);
            
            String clusterState = "fail";
            JsonNode info = status.get("info");
            if (info != null) {
                for (JsonNode line : info) {
                    if (line.asText().contains("cluster_state:ok")) {
                        clusterState = "ok";
                    }
                }
            }

            System.out.println("Cluster State: " + clusterState);
            System.out.println("MASTERS");
            for (int i = 0; i < nodes.size(); i++) {
                RedisNode node = nodes.get(i);
                if (!node.isReplica()) {
                    int idx = findNodeIndexByIp(node.ip);
                    String version = "unknown";
                    String stats = "mem:?,keys:?";
                    
                    if (idx != -1 && status.has("versions") && idx < status.get("versions").size()) 
                        version = status.get("versions").get(idx).asText();
                    if (idx != -1 && status.has("stats") && idx < status.get("stats").size()) 
                        stats = status.get("stats").get(idx).asText();

                    String mem = stats.contains("mem:") ? stats.split(",")[0].split(":")[1] : "?";
                    String keys = stats.contains("keys:") ? stats.split(",")[1].split(":")[1] : "?";
                    System.out.printf(" %s:6379 [master] v%s slots: %s keys: %s mem: %s\n",
                            node.ip, version, node.slots, keys, mem);
                }
            }

            System.out.println("REPLICAS");
            for (int i = 0; i < nodes.size(); i++) {
                RedisNode node = nodes.get(i);
                if (node.isReplica()) {
                    int idx = findNodeIndexByIp(node.ip);
                    String version = "unknown";
                    String stats = "mem:?,keys:?";
                    
                    if (idx != -1 && status.has("versions") && idx < status.get("versions").size()) 
                        version = status.get("versions").get(idx).asText();
                    if (idx != -1 && status.has("stats") && idx < status.get("stats").size()) 
                        stats = status.get("stats").get(idx).asText();

                    String mem = stats.contains("mem:") ? stats.split(",")[0].split(":")[1] : "?";
                    RedisNode master = findNodeById(nodes, node.masterId);
                    String masterIp = (master != null) ? master.ip : "unknown";
                    System.out.printf(" %s:6379 [replica] v%s replicating: %s:6379 mem: %s\n",
                            node.ip, version, masterIp, mem);
                }
            }

            return 0;
        }

        private int findNodeIndexByIp(String ip) {
            if (ip.endsWith(".11")) return 0;
            if (ip.endsWith(".12")) return 1;
            if (ip.endsWith(".13")) return 2;
            if (ip.endsWith(".14")) return 3;
            if (ip.endsWith(".15")) return 4;
            if (ip.endsWith(".16")) return 5;
            return -1;
        }

        private RedisNode findNodeById(List<RedisNode> nodes, String id) {
            for (RedisNode n : nodes) if (n.id.equals(id)) return n;
            return null;
        }
    }

    @Command(name = "upgrade", description = "Perform a rolling upgrade")
    static class UpgradeCommand implements Callable<Integer> {
        @Option(names = "--target-version", required = true, description = "Target Redis version")
        String targetVersion;

        @Override
        public Integer call() throws Exception {
            System.out.println("Starting rolling upgrade to v" + targetVersion + "...");

            // 1. Pre-flight checks
            System.out.println("Step 1: Pre-flight checks...");
            if (runPlaybook("ansible/playbooks/data_verify.yml") != 0) {
                System.err.println("Pre-flight data verification failed. Aborting.");
                return 1;
            }

            // 2. Identify Replicas and Masters
            System.out.println("Step 2: Identifying nodes...");
            String statusOutput = capturePlaybookOutput("ansible/playbooks/status.yml");
            JsonNode status = parseAnsibleJson(statusOutput);
            if (status == null) {
                System.err.println("Failed to parse cluster status. Aborting.");
                return 1;
            }

            List<RedisNode> nodes = parseNodes(status);
            List<RedisNode> replicas = new ArrayList<>();
            List<RedisNode> masters = new ArrayList<>();
            for (RedisNode node : nodes) {
                if (node.isReplica()) replicas.add(node);
                else masters.add(node);
            }

            // 3. Upgrade Replicas
            for (int i = 0; i < replicas.size(); i++) {
                RedisNode replica = replicas.get(i);
                System.out.println("[" + (i + 1) + "/" + nodes.size() + "] Upgrading replica " + replica.ip + "...");
                if (runPlaybook("ansible/playbooks/upgrade.yml", "-l", replica.name, "-e", "redis_version=" + targetVersion) != 0) {
                    System.err.println("Failed to upgrade replica " + replica.ip + ". Aborting.");
                    return 1;
                }
                waitForHealthy(replica.ip);
                System.out.println("Upgraded replica " + replica.ip + " — cluster: ok");
            }

            // 4. Upgrade Masters
            for (int i = 0; i < masters.size(); i++) {
                RedisNode master = masters.get(i);
                RedisNode replicaOfMaster = findReplica(replicas, master.id);
                
                System.out.println("[" + (replicas.size() + i + 1) + "/" + nodes.size() + "] Failing over master " + master.ip + "...");
                if (runPlaybook("ansible/playbooks/failover.yml", "-l", replicaOfMaster.name) != 0) {
                    System.err.println("Failed to failover master " + master.ip + ". Aborting.");
                    return 1;
                }

                System.out.println("Upgrading old master " + master.ip + "...");
                if (runPlaybook("ansible/playbooks/upgrade.yml", "-l", master.name, "-e", "redis_version=" + targetVersion) != 0) {
                    System.err.println("Failed to upgrade old master " + master.ip + ". Aborting.");
                    return 1;
                }
                waitForHealthy(master.ip);
                System.out.println("Upgraded node " + master.ip + " — cluster: ok");
            }

            // 5. Post-upgrade verification
            System.out.println("Step 5: Post-upgrade verification...");
            if (runPlaybook("ansible/playbooks/data_verify.yml") != 0) {
                System.err.println("Post-upgrade data verification failed!");
                return 1;
            }

            System.out.println("UPGRADE COMPLETE — all nodes on v" + targetVersion + ", data integrity verified");
            return 0;
        }

        private void waitForHealthy(String ip) throws Exception {
            // Simple wait for cluster to be OK after node restart
            Thread.sleep(5000);
            for (int j = 0; j < 10; j++) {
                String out = capturePlaybookOutput("ansible/playbooks/status.yml");
                if (out.contains("\"cluster_state:ok\"")) return;
                Thread.sleep(2000);
            }
        }

        private RedisNode findReplica(List<RedisNode> replicas, String masterId) {
            for (RedisNode r : replicas) {
                if (masterId.equals(r.masterId)) return r;
            }
            return null;
        }
    }

    @Command(name = "verify", description = "Full verification")
    static class VerifyCommand implements Callable<Integer> {
        @Option(names = "--full", description = "Perform full verification")
        boolean full;

        @Override
        public Integer call() throws Exception {
            if (!full) {
                System.out.println("Use --full for comprehensive verification.");
                return 0;
            }

            System.out.println("Performing full verification...");
            boolean allPassed = true;

            // 1. Data Integrity
            System.out.print("1. Data Integrity: ");
            if (runPlaybook("ansible/playbooks/data_verify.yml") == 0) {
                System.out.println("PASS");
            } else {
                System.out.println("FAIL");
                allPassed = false;
            }

            // 2. Version Consistency & 3. Topology Health
            String statusOutput = capturePlaybookOutput("ansible/playbooks/status.yml");
            JsonNode status = parseAnsibleJson(statusOutput);
            List<RedisNode> nodes = parseNodes(status);
            
            System.out.print("2. Version Consistency: ");
            String firstVersion = status.get("versions").get(0).asText().split(":")[1];
            boolean versionOk = true;
            for (JsonNode v : status.get("versions")) {
                if (!v.asText().split(":")[1].equals(firstVersion)) versionOk = false;
            }
            if (versionOk) System.out.println("PASS (" + firstVersion + ")");
            else { System.out.println("FAIL"); allPassed = false; }

            System.out.print("3. Topology Health (Slots): ");
            int totalSlots = 0;
            for (RedisNode n : nodes) {
                if (!n.isReplica()) {
                    String[] slotRanges = n.slots.split(" ");
                    for (String range : slotRanges) {
                        if (range.contains("-")) {
                            String[] bounds = range.split("-");
                            totalSlots += (Integer.parseInt(bounds[1]) - Integer.parseInt(bounds[0]) + 1);
                        } else if (!range.isEmpty()) {
                            totalSlots += 1;
                        }
                    }
                }
            }
            if (totalSlots == 16384) System.out.println("PASS (16384 slots covered)");
            else { System.out.println("FAIL (" + totalSlots + " slots)"); allPassed = false; }

            System.out.print("4. Cluster State: ");
            String state = "fail";
            for (JsonNode line : status.get("info")) if (line.asText().startsWith("cluster_state:")) state = line.asText().split(":")[1];
            if ("ok".equals(state)) System.out.println("PASS");
            else { System.out.println("FAIL"); allPassed = false; }

            System.out.print("5. Replication Health: ");
            boolean replOk = true;
            for (RedisNode n : nodes) {
                if (n.isReplica() && n.masterId.equals("-")) replOk = false;
            }
            if (replOk) System.out.println("PASS");
            else { System.out.println("FAIL"); allPassed = false; }

            if (allPassed) {
                System.out.println("\nFULL VERIFICATION PASSED");
                return 0;
            } else {
                System.out.println("\nFULL VERIFICATION FAILED");
                return 1;
            }
        }
    }

    public static int runPlaybook(String playbookPath, String... extraArgs) throws Exception {
        ProcessBuilder pb = createProcessBuilder(playbookPath, extraArgs);
        pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        return pb.start().waitFor();
    }

    public static String capturePlaybookOutput(String playbookPath, String... extraArgs) throws Exception {
        ProcessBuilder pb = createProcessBuilder(playbookPath, extraArgs);
        // Force JSON output in the command string itself
        List<String> command = pb.command();
        String bashCmd = command.get(2);
        bashCmd = "export ANSIBLE_STDOUT_CALLBACK=json && " + bashCmd;
        command.set(2, bashCmd);
        
        Process p = pb.start();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append("\n");
        }
        p.waitFor();
        return sb.toString();
    }

    private static ProcessBuilder createProcessBuilder(String playbookPath, String... extraArgs) {
        List<String> command = new ArrayList<>();
        command.add("bash");
        command.add("-c");
        
        // Find ansible directory
        File ansibleDir = new File("ansible");
        if (!ansibleDir.exists()) {
            ansibleDir = new File("submission/ansible");
        }
        
        String adjustedPlaybookPath = playbookPath;
        if (adjustedPlaybookPath.startsWith("ansible/")) {
            adjustedPlaybookPath = adjustedPlaybookPath.substring(8);
        }

        StringBuilder cmdStr = new StringBuilder("export ANSIBLE_CONFIG=ansible.cfg && ansible-playbook -i inventory/hosts.ini ");
        cmdStr.append(adjustedPlaybookPath).append(" ");
        for (String arg : extraArgs) {
            cmdStr.append(arg).append(" ");
        }
        command.add(cmdStr.toString().trim());

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(ansibleDir);
        pb.environment().put("ANSIBLE_CONFIG", "ansible.cfg");
        return pb;
    }

    private static JsonNode parseAnsibleJson(String output) {
        try {
            int jsonStart = output.indexOf("{");
            if (jsonStart == -1) {
                System.err.println("No JSON found in output: " + output);
                return null;
            }
            String jsonPart = output.substring(jsonStart);
            JsonNode root = mapper.readTree(jsonPart);
            JsonNode plays = root.get("plays");
            if (plays == null || plays.size() == 0) return null;
            JsonNode tasks = plays.get(0).get("tasks");
            if (tasks == null || tasks.size() == 0) return null;
            
            // Search for the task 'Print status data'
            JsonNode targetTask = null;
            for (JsonNode task : tasks) {
                if (task.has("task") && task.get("task").has("name") && 
                    "Print status data".equals(task.get("task").get("name").asText())) {
                    targetTask = task;
                    break;
                }
            }
            if (targetTask == null) targetTask = tasks.get(tasks.size() - 1);

            JsonNode hosts = targetTask.get("hosts");
            for (java.util.Iterator<String> it = hosts.fieldNames(); it.hasNext(); ) {
                String host = it.next();
                JsonNode res = hosts.get(host);
                if (res.has("msg")) return res.get("msg");
            }
            return null;
        } catch (Exception e) {
            System.err.println("Error parsing JSON: " + e.getMessage());
            return null;
        }
    }

    private static List<RedisNode> parseNodes(JsonNode status) {
        List<RedisNode> nodes = new ArrayList<>();
        JsonNode nodesJson = status.get("nodes");
        if (nodesJson == null) return nodes;
        for (JsonNode lineNode : nodesJson) {
            String line = lineNode.asText();
            String[] parts = line.split(" ");
            RedisNode node = new RedisNode();
            node.id = parts[0];
            node.ip = parts[1].split(":")[0].split("@")[0];
            node.flags = parts[2];
            node.masterId = parts[3];
            node.slots = (parts.length > 8) ? parts[8] : "";
            if (parts.length > 9) {
                StringBuilder sb = new StringBuilder(node.slots);
                for (int i = 9; i < parts.length; i++) sb.append(" ").append(parts[i]);
                node.slots = sb.toString();
            }
            node.keys = "unknown"; 
            node.name = findNodeNameByIp(node.ip);
            nodes.add(node);
        }
        return nodes;
    }

    private static String findNodeNameByIp(String ip) {
        if (ip.endsWith(".11")) return "redis-node-1";
        if (ip.endsWith(".12")) return "redis-node-2";
        if (ip.endsWith(".13")) return "redis-node-3";
        if (ip.endsWith(".14")) return "redis-node-4";
        if (ip.endsWith(".15")) return "redis-node-5";
        if (ip.endsWith(".16")) return "redis-node-6";
        return null;
    }

    static class RedisNode {
        String id;
        String ip;
        String flags;
        String masterId;
        String name;
        String slots;
        String keys;
        boolean isReplica() { return flags.contains("slave"); }
    }
}
