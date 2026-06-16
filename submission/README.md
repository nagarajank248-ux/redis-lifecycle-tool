# Redis Cluster Lifecycle Tool

A robust, enterprise-ready orchestration tool for managing the complete lifecycle of a 6-node Redis Cluster. This project combines the power of **Java** for logic orchestration and **Ansible** for configuration management, all running within a containerized infrastructure.

---

## 🌟 Key Features

- **Automated Provisioning**: One-command cluster setup with specific Redis versions compiled from source.
- **Zero-Downtime Rolling Upgrade**: Sophisticated upgrade logic that preserves availability by orchestrating failovers.
- **Deterministic Data Operations**: Seed and verify data across the cluster to ensure consistency.
- **Comprehensive Status & Health**: Real-time cluster topology, version tracking, memory usage, and key counts.
- **Full Verification Suite**: Deep health checks covering data integrity, topology, replication, and version consistency.

---

## 🏗 Architecture

The tool follows a layered architecture to ensure reliability and maintainability:

1.  **User Interface (`redis-tool`)**: A bash wrapper that handles environment checks (Java, Ansible, Docker) and builds the Java application if necessary.
2.  **Orchestration Layer (Java CLI)**: Built with `picocli`, this layer manages the high-level workflow, processes JSON output from Ansible, and implements complex logic like the rolling upgrade sequence.
3.  **Execution Layer (Ansible)**: A set of playbooks and roles that perform idempotent actions on the Redis nodes (installing dependencies, compiling Redis, managing services, cluster formation).
4.  **Infrastructure (Docker/Podman)**: 6 Ubuntu-based containers networked together to simulate a real-world distributed cluster.

---

## 📂 Project Structure

```text
.
├── redis-tool                # Entrypoint script (Bash)
├── infra/                    # Docker Compose & Containerfile for nodes
├── java-cli/                 # Java source code (Picocli + Maven)
├── ansible/                  # Ansible playbooks and roles
│   ├── inventory/            # Node definitions (hosts.ini)
│   ├── playbooks/            # Provision, Status, Upgrade, Data operations
│   └── roles/                # Redis installation and configuration logic
└── output/                   # Log outputs from various tool runs
```

---

## 🚀 Getting Started

### 1. Prerequisites

Ensure you have the following installed:
- **Docker** or **Podman**
- **Ansible** 2.14+
- **Java 11+** (JDK)
- **Maven** (optional, the script can use the bundled version)

### 2. Initialize Infrastructure

Spin up the 6-node environment:
```bash
cd submission
docker compose -f infra/compose.yml up -d --build
```

### 3. Usage Examples

The `redis-tool` script provides a seamless interface to all functionalities.

#### **Provision the Cluster**
Installs dependencies and forms the cluster (v7.0.15).
```bash
./redis-tool provision --version 7.0.15
```

#### **Data Operations**
Seed the cluster with deterministic data and verify it.
```bash
./redis-tool data seed --keys 1000
./redis-tool data verify --keys 1000
```

#### **Monitor Status**
Get a detailed view of masters, replicas, slots, and versions.
```bash
./redis-tool status
```

#### **Rolling Upgrade**
Upgrade the entire cluster to a new version (e.g., 7.2.4) without downtime.
```bash
./redis-tool upgrade --target-version 7.2.4
```

#### **Full Health Verification**
Perform a deep check of the cluster's health.
```bash
./redis-tool verify --full
```

---

## 🔄 Rolling Upgrade Strategy

The tool implements a safety-first rolling upgrade process:

1.  **Pre-flight Integrity**: Verifies data and cluster health before starting.
2.  **Replica Upgrades**: Upgrades all replica nodes first (non-disruptive).
3.  **Orchestrated Failover**:
    - For each master, the tool triggers a `CLUSTER FAILOVER`.
    - A healthy, already-upgraded replica is promoted to master.
    - The old master (now a replica) is upgraded.
4.  **Wait for Recovery**: Ensures the cluster state is `ok` before proceeding to the next node.
5.  **Post-flight Verification**: Confirms all nodes are on the target version and data is intact.

---

## 🛠 Technical Rationale

- **Precision over Speed**: Redis is compiled from source on the nodes. This ensures we use the exact version requested, fulfilling precision requirements.
- **Hybrid Orchestration**: While Ansible is great for tasks, Java provides better control flow for complex logic like identifying master-replica pairs and handling manual failovers based on real-time cluster state.
- **Deterministic Testing**: The `data seed` command uses a deterministic algorithm, allowing the `verify` command to confirm integrity without needing a secondary database for comparison.

---

## ❓ Troubleshooting

- **SSH Errors**: If the tool fails to connect, the `redis-tool` script automatically attempts to fix SSH key permissions (especially useful on WSL/Windows).
- **Port Conflicts**: Ensure ports `2221-2226` and `6371-6376` are free on your host.
- **Container Runtime**: The tool automatically detects if you are using `docker` or `podman`.
