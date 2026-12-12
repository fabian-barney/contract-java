package media.barney.contract.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SpringBootDependencyResolutionIT {

    // Room for the Resolver retries from .mvn/maven.config: one HTTP 429-throttled request may take about 3 minutes.
    private static final Duration PROCESS_TIMEOUT = Duration.ofMinutes(10);
    private static final String SPRING_BOOT_SMOKE_LINE_PROPERTY = "spring.boot.smoke.line";
    private static final String DEFAULT_SPRING_BOOT_LINE = "4.2";
    private static final List<String> INSTALLED_PROJECT_ARTIFACTS =
            List.of("contract-core", "contract-spring-boot-starter");
    // A media.barney dependency in the dependency:resolve listing, after any log-level prefix (coloured or not).
    private static final Pattern RESOLVED_PROJECT_ARTIFACT =
            Pattern.compile("^\\S*\\s+media\\.barney:([^:\\s]+):", Pattern.MULTILINE);

    @Test
    void resolvesStarterWithSupportedSpringBootLines(@TempDir Path tempDirectory) throws Exception {
        String requestedSmokeLine = optionalProperty(SPRING_BOOT_SMOKE_LINE_PROPERTY);
        assertBuildUsesPinnedSpringBootVersion(
                requestedSmokeLine == null ? DEFAULT_SPRING_BOOT_LINE : requestedSmokeLine);

        Path localRepository = Files.createDirectories(tempDirectory.resolve("local-repository"));
        Path reactorRoot = Path.of(requiredProperty("reactor.root"));
        String contractVersion = requiredProperty("contract.version");

        installParentPom(localRepository, reactorRoot, contractVersion);
        for (String artifactId : INSTALLED_PROJECT_ARTIFACTS) {
            installProjectArtifact(localRepository, reactorRoot, contractVersion, artifactId);
        }
        assertAutoConfigurationImports(reactorRoot
                .resolve("contract-spring-boot-starter")
                .resolve("target")
                .resolve("contract-spring-boot-starter-" + contractVersion + ".jar"));

        if (requestedSmokeLine != null) {
            resolveSmokeProject(localRepository, requestedSmokeLine, springBootVersion(requestedSmokeLine));
            return;
        }

        resolveSmokeProject(localRepository, "4.0", springBootVersion("4.0"));
        resolveSmokeProject(localRepository, "4.1", springBootVersion("4.1"));
        resolveSmokeProject(localRepository, "4.2", springBootVersion("4.2"));
    }

    private static void assertBuildUsesPinnedSpringBootVersion(String bootLine) {
        String selectedVersion = requiredProperty("selected.spring.boot.version");
        String pinnedVersion = springBootVersion(bootLine);
        assertEquals(
                pinnedVersion,
                selectedVersion,
                () -> String.format(
                        "The build compiled and tested against Spring Boot %s, but the %s line is pinned to %s "
                                + "(spring.boot.%s.version in the root pom.xml). Put patch updates in that pin and "
                                + "keep the starter's spring.boot.version a reference to it. A non-default line "
                                + "needs its spring-boot-<line> profile, and DEFAULT_SPRING_BOOT_LINE must match "
                                + "the starter's default line.",
                        selectedVersion, bootLine, pinnedVersion, bootLine.replace(".", "")));
    }

    private static void installProjectArtifact(
            Path localRepository, Path reactorRoot, String contractVersion, String artifactId) throws Exception {
        Path jar =
                reactorRoot.resolve(artifactId).resolve("target").resolve(artifactId + "-" + contractVersion + ".jar");
        Path pom = resolvedPom(reactorRoot.resolve(artifactId).resolve("pom.xml"), contractVersion);

        assertTrue(Files.isRegularFile(jar), () -> String.format("Missing packaged artifact: %s", jar));
        assertTrue(Files.isRegularFile(pom), () -> String.format("Missing module POM: %s", pom));

        runMaven(reactorRoot, localRepository, installGoal(), "-Dfile=" + jar, "-DpomFile=" + pom, "-Dpackaging=jar");
    }

    private static void installParentPom(Path localRepository, Path reactorRoot, String contractVersion)
            throws Exception {
        Path parentPom = resolvedPom(reactorRoot.resolve("pom.xml"), contractVersion);

        assertTrue(Files.isRegularFile(parentPom), () -> String.format("Missing parent POM: %s", parentPom));

        runMaven(
                reactorRoot,
                localRepository,
                installGoal(),
                "-Dfile=" + parentPom,
                "-DpomFile=" + parentPom,
                "-Dpackaging=pom");
    }

    private static Path resolvedPom(Path pom, String contractVersion) throws IOException {
        assertTrue(Files.isRegularFile(pom), () -> String.format("Missing POM: %s", pom));
        Path resolvedPom = Files.createTempFile("contract-java-pom-", ".xml");
        String content = Files.readString(pom, StandardCharsets.UTF_8)
                .replace("${revision}", contractVersion)
                .replace("${project.version}", contractVersion);
        Files.writeString(resolvedPom, content, StandardCharsets.UTF_8);
        return resolvedPom;
    }

    private static void resolveSmokeProject(Path localRepository, String bootLine, String bootVersion)
            throws Exception {
        Path projectDirectory = Files.createTempDirectory(localRepository.getParent(), "boot-" + bootLine + "-");
        Files.writeString(projectDirectory.resolve("pom.xml"), smokePom(bootVersion), StandardCharsets.UTF_8);
        // Maven looks for .mvn/maven.config from the POM's directory upwards. The temporary smoke project has none,
        // so it gets a copy of the repository's resolver retry settings.
        Path mavenConfig = Path.of(".mvn", "maven.config");
        Files.createDirectories(projectDirectory.resolve(".mvn"));
        Files.copy(
                Path.of(requiredProperty("reactor.root")).resolve(mavenConfig), projectDirectory.resolve(mavenConfig));

        ProcessResult result = runMaven(projectDirectory, localRepository, dependencyResolveGoal());

        assertTrue(
                result.output().contains("media.barney:contract-spring-boot-starter:jar:" + contractVersion()),
                () -> String.format("Starter was not resolved for Spring Boot %s:%n%s", bootVersion, result.output()));
        assertTrue(
                result.output().contains("media.barney:contract-core:jar:" + contractVersion()),
                () -> String.format("Core was not resolved for Spring Boot %s:%n%s", bootVersion, result.output()));
        assertTrue(
                result.output().contains("org.springframework.boot:spring-boot:jar:" + bootVersion),
                () -> String.format("Spring Boot was not resolved for %s:%n%s", bootVersion, result.output()));
        assertTrue(
                result.output().contains("org.springframework.boot:spring-boot-autoconfigure:jar:" + bootVersion),
                () -> String.format(
                        "Spring Boot auto-configuration was not aligned to %s:%n%s", bootVersion, result.output()));
        Set<String> resolvedProjectArtifacts = RESOLVED_PROJECT_ARTIFACT
                .matcher(result.output())
                .results()
                .map(match -> match.group(1))
                .collect(Collectors.toSet());
        assertEquals(
                Set.copyOf(INSTALLED_PROJECT_ARTIFACTS),
                resolvedProjectArtifacts,
                () -> String.format(
                        "The media.barney artifacts in the dependency:resolve listing for Spring Boot %s differ from "
                                + "INSTALLED_PROJECT_ARTIFACTS. A project artifact this test does not install resolves "
                                + "from the build's local repository, which consumers do not have. Add it to "
                                + "INSTALLED_PROJECT_ARTIFACTS:%n%s",
                        bootVersion, result.output()));
    }

    private static void assertAutoConfigurationImports(Path jar) throws IOException {
        try (ZipFile zipFile = new ZipFile(jar.toFile())) {
            assertTrue(
                    zipFile.getEntry("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")
                            != null,
                    () -> String.format("Starter jar is missing AutoConfiguration.imports: %s", jar));
        }
    }

    private static String smokePom(String bootVersion) {
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>example</groupId>
                  <artifactId>contract-spring-boot-smoke</artifactId>
                  <version>1.0.0</version>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-dependencies</artifactId>
                        <version>%s</version>
                        <type>pom</type>
                        <scope>import</scope>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>media.barney</groupId>
                      <artifactId>contract-spring-boot-starter</artifactId>
                      <version>%s</version>
                    </dependency>
                    <dependency>
                      <groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """.formatted(bootVersion, contractVersion());
    }

    private static ProcessResult runMaven(Path workingDirectory, Path localRepository, String... arguments)
            throws Exception {
        List<String> mavenArguments = new java.util.ArrayList<>(List.of(
                "-B",
                "-ntp",
                "-f",
                workingDirectory.resolve("pom.xml").toString(),
                "-Dmaven.repo.local=" + localRepository,
                // The build's local repository is a read-only tail: artifacts the build already has are not
                // downloaded again, and this test's installs stay in its own local repository, which Maven reads first.
                "-Dmaven.repo.local.tail=" + requiredProperty("build.local.repository")));
        mavenArguments.addAll(List.of(arguments));
        Path outputFile = Files.createTempFile("contract-spring-boot-smoke-", ".log");

        Process process = new ProcessBuilder(mavenCommand(mavenArguments))
                .directory(Path.of(requiredProperty("reactor.root")).toFile())
                .redirectErrorStream(true)
                .redirectOutput(outputFile.toFile())
                .start();
        boolean finished = process.waitFor(PROCESS_TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor();
        }

        String output = Files.readString(outputFile, StandardCharsets.UTF_8);
        assertTrue(finished, () -> String.format("Maven timed out in %s:%n%s", workingDirectory, output));
        assertTrue(process.exitValue() == 0, () -> String.format("Maven failed in %s:%n%s", workingDirectory, output));

        return new ProcessResult(output);
    }

    private static List<String> mavenCommand(List<String> mavenArguments) {
        Path mavenBin = Path.of(requiredProperty("maven.home")).resolve("bin");
        boolean windows =
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (windows) {
            // With /s, cmd.exe strips only the outer pair of quotes, so every argument keeps its own quotes and may
            // contain spaces. Without /s, two quoted arguments make cmd.exe strip the quotes around mvn.cmd.
            String commandLine = Stream.concat(
                            Stream.of(mavenBin.resolve("mvn.cmd").toString()), mavenArguments.stream())
                    .map(argument -> '"' + argument + '"')
                    .collect(Collectors.joining(" ", "\"", "\""));
            return List.of("cmd.exe", "/d", "/s", "/c", commandLine);
        }

        List<String> command = new java.util.ArrayList<>();
        command.add(mavenBin.resolve("mvn").toString());
        command.addAll(mavenArguments);
        return command;
    }

    private static String installGoal() {
        return "org.apache.maven.plugins:maven-install-plugin:" + requiredProperty("maven.install.plugin.version")
                + ":install-file";
    }

    private static String dependencyResolveGoal() {
        return "org.apache.maven.plugins:maven-dependency-plugin:"
                + requiredProperty("maven.dependency.plugin.version")
                + ":resolve";
    }

    private static String contractVersion() {
        return requiredProperty("contract.version");
    }

    private static String springBootVersion(String bootLine) {
        return switch (bootLine) {
            case "4.0" -> requiredProperty("spring.boot.40.version");
            case "4.1" -> requiredProperty("spring.boot.41.version");
            case "4.2" -> requiredProperty("spring.boot.42.version");
            default ->
                throw new IllegalArgumentException(String.format(
                        "Unsupported Spring Boot smoke-test line '%s'. Supported lines: 4.0, 4.1, 4.2", bootLine));
        };
    }

    private static String optionalProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            return null;
        }

        return value;
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(String.format("Missing required system property '%s'", name));
        }

        return value;
    }

    private record ProcessResult(String output) {}
}
