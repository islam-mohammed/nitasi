# Local development

Everything a developer needs runs on their own machine. Nothing here touches a cloud
provider, and every piece of data is synthetic.

## Local services

`compose.yaml` starts them; the dev container starts them too.

| Service | Purpose | From your machine | From the dev container |
| --- | --- | --- | --- |
| PostgreSQL 18 | Main database | `localhost:5432` | `postgres:5432` |
| Apache Kafka 4.4 | Event log fed by the outbox | `localhost:9092` | `kafka:19092` |
| Keycloak 26.8 | Sign-in | http://localhost:8180 | http://keycloak:8080 |
| Temporal (dev server) | Long-running workflows | `localhost:7233`, UI http://localhost:8233 | `temporal:7233` |
| SeaweedFS 4.55 | S3-compatible file storage | http://localhost:8333 | http://s3:8333 |

Local user names and passwords are in `compose.yaml`. They are for a laptop only and are not
secrets. Temporal's dev server keeps its state in memory, so it starts empty after a restart.

## Technology records

The repository rule is to record, for each new technology, how far it scales and what it would
cost to replace.

| Technology | Used for | How far it scales | Cost to replace |
| --- | --- | --- | --- |
| Dev container (open specification, containers.dev) | One development environment on every operating system | Not a production concern; one container per developer | Low: it is a JSON file and a compose file. Without it, developers install Java, Node and Docker themselves |
| SeaweedFS | Local S3-compatible storage, standing in for the cloud provider's object storage | Built to scale to billions of files, far beyond local needs | Low: the core speaks only the S3 protocol, so any S3-compatible store replaces it by changing an endpoint |
| Temporal dev server | Local stand-in for the Temporal cluster | One process, in memory; development only | None for the application: the same client code talks to a full cluster |
| Keycloak in development mode | Local stand-in for the production identity server | Development mode is single-node with an in-memory database | None for the application: production runs the same Keycloak in production mode |

MinIO, the usual local S3 store, stopped publishing community images in October 2025, which
is why SeaweedFS is used here.

## How this is kept working

The **Dev environment** pipeline check runs whenever the development environment changes. It
starts every service and waits until each is healthy, then builds the dev container, checks the
tool versions inside it and builds the core there.
