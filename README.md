# Testcontainers for WSL Containers

Run existing Java integration tests on Windows using **WSL Containers (`wslc.exe`)** as the container runtime. Add
`testcontainers-wslc` to your test classpath and keep using standard Testcontainers modules such as
`PostgreSQLContainer` and `GenericContainer`.

The bridge provides the subset of the Docker Engine API those tests need. It starts automatically inside the test JVM
and translates requests to `wslc.exe`. No separate bridge service is required.

**Status:** Experimental. Tested with Testcontainers **2.0.5**, Redis 7, and PostgreSQL 16 and 17 on real WSL
Containers.

## Get started

You need **Java 25 or newer**, **Testcontainers 2.x**, and a Windows installation where `wslc.exe` works. Check that the
Java process can find and run the CLI:

```powershell
wslc --version
wslc container list
```

### 1. Add the test dependency

To try the snapshot locally, run `mvn clean install` from this repository first. To consume a published build instead,
see [GitHub Packages](#github-packages).

```xml
<dependency>
    <groupId>dev.alkon.testcontainers</groupId>
    <artifactId>testcontainers-wslc</artifactId>
    <version>0.1.0</version>
    <scope>test</scope>
</dependency>
```

Keep your existing Testcontainers modules and align their versions. The bridge does not add database modules or JDBC
drivers.

### 2. Run your tests

In a PowerShell session dedicated to WSLC:

```powershell
$env:TESTCONTAINERS_RYUK_DISABLED = "true"
mvn "-Dtestcontainers.wslc.mode=prefer" verify
```

Look for `Found Docker environment with WSLC experimental embedded Docker API bridge (CLI)` to confirm which provider
was selected. Your existing Testcontainers calls stay the same. For example, with `testcontainers-postgresql` and the
PostgreSQL JDBC driver on the classpath:

```java
import org.testcontainers.postgresql.PostgreSQLContainer;

// Inside a test:
try(var postgres = new PostgreSQLContainer("postgres:16-alpine")){
        postgres.

start();
// Connect using postgres.getJdbcUrl(), getUsername(), and getPassword().
}
```

Ryuk needs a Docker socket inside its container, which the bridge does not provide. The environment variable disables
Ryuk for the **whole test JVM**, even if Docker is selected. Keep it scoped to WSLC runs. The bridge removes its own
containers on normal shutdown; a crash or forced termination can leave containers behind.

## Runtime selection

Testcontainers discovers the provider using Java's `ServiceLoader`. When selected, the bridge listens on a dynamically
assigned `127.0.0.1` port; leave `DOCKER_HOST` unset unless you intend to use an explicit Docker endpoint.

| JVM property                                |  Default   | Effect                                                                                                              |
|---------------------------------------------|:----------:|---------------------------------------------------------------------------------------------------------------------|
| `testcontainers.wslc.mode`                  |   `auto`   | Tries WSLC after the usual Docker providers. Use `prefer` to give WSLC higher SPI priority, or `off` to disable it. |
| `testcontainers.wslc.executable`            | `wslc.exe` | Set a full executable path if the CLI is not on `PATH`.                                                             |
| `testcontainers.wslc.commandTimeoutSeconds` |   `180`    | Timeout for non-streaming CLI commands.                                                                             |

`prefer` does not override an explicit Docker host or a valid provider saved in `~/.testcontainers.properties`. Docker
fallback happens during discovery; a failed WSLC operation does not restart the test on Docker. On non-Windows platforms
the WSLC provider is inactive.

## Supported use cases

- Pull images and run individual containers with environment variables, labels, and published loopback TCP ports.
- Copy files into containers before or after startup. The bridge streams `PUT /containers/{id}/archive` to
  `wslc cp -`. For pre-start uploads it uses `wslc create` and `wslc start` so the entrypoint sees the files.
- Wait on PostgreSQL startup logs or a published port, stream logs, and run non-interactive commands such as
  `redis-cli ping`.
- Inspect, stop, and remove containers created by the current test JVM. Shutdown cleanup does not prune shared images.

The bridge does not support custom networks, volumes, bind mounts, copying files out of containers, Docker Compose, or container reuse. The
local HTTP endpoint is unauthenticated and intended for trusted development machines.
See [the endpoint list and technical limits](SUMARY.md).

## Build and test the bridge

```bash
mvn clean verify
```

The default test suite uses a simulated backend and does not need WSLC or Docker. To also run the Windows smoke tests
against WSLC:

```powershell
$env:TESTCONTAINERS_RYUK_DISABLED = "true"
$env:WSLC_REAL_IT = "true"
mvn "-Dtestcontainers.wslc.mode=prefer" "-Dit.test=WslcSmokeIT" verify
```

`WslcSmokeIT` checks file upload and readback, Redis `PONG`, and a PostgreSQL JDBC `SELECT 42`. `WSLC_REAL_IT` is only for this project's tests.

## GitHub Packages

The **Maven build** workflow compiles and tests branch pushes and pull requests on Java 25.

To publish a release, open **Actions → Release → Run workflow**, select the default branch, and enter a version such
as `0.1.0`. The workflow updates `pom.xml`, verifies the build, pushes the version commit and `v0.1.0` tag, deploys to
GitHub Packages, and publishes a GitHub Release. Repository rules must permit the workflow token to push the version
commit and tag. If publishing fails after the tag is pushed, use **Re-run failed jobs** on the same run.

To consume a release, use its version in the dependency above and add this Maven repository to the consumer POM,
replacing `owner/repository` with the publishing repository in lowercase:

```xml
<repositories>
    <repository>
        <id>github</id>
        <url>https://maven.pkg.github.com/owner/repository</url>
    </repository>
</repositories>
```

Add a matching `github` server entry to `~/.m2/settings.xml` with your GitHub username and a classic personal access
token with `read:packages` and access to the repository.
See [GitHub's Maven registry guide](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-apache-maven-registry)
for authentication details. This workflow does not publish to Maven Central.
