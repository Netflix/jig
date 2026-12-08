/*
 * Copyright 2026 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.netflix.tools.jig.test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.Attributes.Name;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import com.netflix.tools.jig.Jig;
import com.netflix.tools.jig.module.ModuleRepositorySession;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contract checks on every Gradle version; detailed scenarios at API and cache boundaries. */
@EnabledOnOs({OS.LINUX, OS.MAC})
@EnabledIf("availableJdks")
@ParameterizedClass(name = "Gradle {0}")
@MethodSource("gradleVersions")
class GradleIntegrationTest {
    @Parameter
    GradleDistribution gradle;

    @TempDir
    Path temporaryDirectory;

    @Test
    void discoveryDoesNotResolveDependenciesAndSourceQueriesDoNotCompile() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root()
                .resolve("prevent-resolution"),
                "");
        String projects = run("gradle", "--root-project-dir",
                fixture.root().toString(), "--list-project-paths");
        assertEquals(List.of(":", ":app", ":library", ":plain"), projects.lines().toList());
        assertEquals("", run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":plain", "--list-source-sets"));
        Files.delete(fixture.root().resolve("prevent-resolution"));
        String source = resolve(fixture, "compile", "source-path,release");
        assertTrue(source.contains(fixture.app()
                .resolve("sources/java")
                .toString()),
                source);
        if (supportsRelease()) {
            assertTrue(source.contains("--release\n" + javaRelease()), source);
        }
        assertFalse(Files.exists(fixture.app()
                .resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    void attachesSourcesForReferencedSourceSetOutputs() throws Exception {
        var fixture = fixture(false);
        Path main = fixture.app().resolve("sources/java/app/Shared.java");
        Files.writeString(main, "package app; public class Shared { public static int value() { return 42; } }\n");
        Path test = Files.createDirectories(fixture.app().resolve("src/test/java/app")).resolve("SharedTest.java");
        Files.writeString(test, "package app; public class SharedTest { int value = Shared.value(); }\n");
        for (String classpath : List.of("compile", "runtime")) {
            String source = resolve(fixture, "test", classpath, "source-path");
            assertTrue(source.contains(main.getParent().getParent().toString()), source);
            assertTrue(source.contains(test.getParent().getParent().toString()), source);
            Path arguments = temporaryDirectory.resolve(classpath + ".args");
            Files.writeString(arguments, source);
            Path classes = temporaryDirectory.resolve(classpath + " classes");
            execute("javac", "@" + arguments, "-proc:none", "-d", classes.toString(), test.toString());
            assertTrue(Files.isRegularFile(classes.resolve("app/Shared.class")));
            assertTrue(Files.isRegularFile(classes.resolve("app/SharedTest.class")));
        }
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    void resolutionCacheReusesAnswersAndRefreshInvokesGradle() throws Exception {
        var fixture = fixture(false);
        Path evaluations = fixture.root().resolve("evaluations.txt");
        Files.writeString(fixture.root().resolve("build.gradle"), "\nfile('evaluations.txt') << 'evaluated\\n'\n", StandardOpenOption.APPEND);
        String[] request = {"gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--source-set", "main",
                "--classpath", "compile", "-r", "source-path,release"};
        String first = run(request);
        assertEquals(first, run(request));
        assertEquals(1, Files.readAllLines(evaluations).size());
        Path build = fixture.app().resolve("build.gradle");
        String original = Files.readString(build);
        Files.writeString(build, original + "\n// another branch\n");
        assertEquals(first, run(request));
        assertEquals(2, Files.readAllLines(evaluations).size());
        Files.writeString(build, original);
        assertEquals(first, run(request));
        assertEquals(2, Files.readAllLines(evaluations).size());
        var refresh = new ArrayList<>(List.of(request));
        refresh.add("--refresh");
        assertEquals(first, run(refresh.toArray(String[]::new)));
        assertEquals(3, Files.readAllLines(evaluations).size());
    }

    @Test
    @EnabledIf("detailedCoverage")
    void sourceResolutionRefreshesWhenCachedDependenciesDisappear() throws Exception {
        var fixture = fixture(false);
        Path dependencies = Files.createDirectories(fixture.root().resolve("dependencies"));
        Path original = dependencies.resolve("original.jar");
        jar(original, null);
        Files.writeString(fixture.root().resolve("build.gradle"), "\nfile('evaluations.txt') << 'evaluated\\n'\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                dependencies { implementation fileTree(dir: rootProject.file('dependencies'), include: '*.jar') }
                """, StandardOpenOption.APPEND);
        String[] request = {"gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", "main", "--classpath", "compile", "--lenient", "-r", "class-path,source-path"};
        String first = run(request);
        assertTrue(first.contains(original.toString()), first);
        assertEquals(first, run(request));
        assertEquals(1, Files.readAllLines(fixture.root().resolve("evaluations.txt")).size());

        Files.delete(original);
        Path replacement = dependencies.resolve("replacement.jar");
        jar(replacement, null);
        String refreshed = run(request);
        assertTrue(refreshed.contains(replacement.toString()), refreshed);
        assertFalse(refreshed.contains(original.toString()), refreshed);
        assertEquals(refreshed, run(request));
        assertEquals(2, Files.readAllLines(fixture.root().resolve("evaluations.txt")).size());
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void sourceResolutionCachesAvailableContextsWhenAnotherContextCannotResolve() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                sourceSets { broken }
                configurations.brokenRuntimeClasspath.incoming.beforeResolve {
                    throw new GradleException('broken runtime context')
                }
                """, StandardOpenOption.APPEND);
        String compile = resolve(fixture, "main", "compile", "class-path,source-path");
        assertTrue(compile.contains(fixture.app().resolve("sources/java").toString()), compile);
        String runtime = resolve(fixture, "main", "runtime", "class-path,source-path");
        assertTrue(runtime.contains(fixture.app().resolve("sources/java").toString()), runtime);
        var output = new StringWriter();
        var error = new StringWriter();
        int status = new Jig().run(new PrintWriter(output, true), new PrintWriter(error, true),
                "gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", "broken", "--classpath", "runtime", "-r", "class-path,source-path");
        assertEquals(1, status, error.toString());
        assertEquals("", output.toString());
        assertTrue(error.toString().contains("broken runtime context"), error.toString());
    }

    @Test
    void lenientResolutionRetainsAvailableArtifactsWhenOneDependencyIsMissing() throws Exception {
        var fixture = fixture(false);
        Files.createDirectories(fixture.root().resolve("repository"));
        Files.writeString(fixture.app().resolve("build.gradle"), """
                repositories { maven { url = rootProject.file('repository') } }
                dependencies { implementation 'missing:artifact:1.0' }
                """, StandardOpenOption.APPEND);
        var strictOutput = new StringWriter();
        var strictError = new StringWriter();
        int strictStatus = new Jig().run(new PrintWriter(strictOutput, true), new PrintWriter(strictError, true),
                "gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", "main", "--classpath", "compile", "-r", "class-path,source-path");
        assertTrue(strictStatus != 0, strictError.toString());
        assertEquals("", strictOutput.toString());
        assertTrue(strictError.toString().contains("missing:artifact:1.0"), strictError.toString());

        String lenient = run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", "main", "--classpath", "compile", "-r", "class-path,source-path", "--lenient");
        assertTrue(lenient.contains(fixture.root().resolve("shared.jar").toString()), lenient);
        assertTrue(lenient.contains(fixture.root().resolve("plain.jar").toString()), lenient);
        String test = run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", "test", "--classpath", "compile", "-r", "class-path,source-path", "--lenient");
        assertTrue(test.contains(fixture.app().resolve("sources/java").toString()), test);
    }

    @Test
    void discoveryCacheTracksAppliedScriptsAndRefreshesOnRequest() throws Exception {
        var fixture = fixture(false);
        Path applied = fixture.root().resolve("shared.gradle");
        Files.writeString(applied, "sourceSets { custom }\n");
        Files.writeString(fixture.app().resolve("build.gradle"), "\napply from: rootProject.file('shared.gradle')\n", StandardOpenOption.APPEND);
        Path evaluations = fixture.root().resolve("evaluations.txt");
        Files.writeString(fixture.root().resolve("build.gradle"), "\nfile('evaluations.txt') << 'evaluated\\n'\n", StandardOpenOption.APPEND);
        String[] arguments = {"gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv"};
        String first = run(arguments);
        assertTrue(first.contains("\tcustom\t"), first);
        assertEquals(first, run(arguments));
        assertEquals(1, Files.readAllLines(evaluations).size());
        Files.writeString(applied, "sourceSets { changed }\n");
        String changed = run(arguments);
        assertTrue(changed.contains("\tchanged\t"), changed);
        assertFalse(changed.contains("\tcustom\t"), changed);
        assertEquals(2, Files.readAllLines(evaluations).size());
        var refreshed = new ArrayList<>(List.of(arguments));
        refreshed.add("--refresh");
        assertEquals(changed, run(refreshed.toArray(String[]::new)));
        assertEquals(3, Files.readAllLines(evaluations).size());
    }

    @Test
    @EnabledIf("detailedSettingsCacheCoverage")
    void discoveryCacheTracksAppliedKotlinScripts() throws Exception {
        var fixture = fixture(false);
        Files.delete(fixture.app().resolve("build.gradle"));
        Files.writeString(fixture.app().resolve("build.gradle.kts"), "plugins { java }\napply(from = rootProject.file(\"shared.gradle.kts\"))\n");
        Path applied = fixture.root().resolve("shared.gradle.kts");
        Files.writeString(applied, "extensions.configure<org.gradle.api.tasks.SourceSetContainer> { create(\"custom\") }\n");
        String[] arguments = {"gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv"};
        String first = run(arguments);
        assertTrue(first.contains("\tcustom\t"), first);
        assertEquals(first, run(arguments));
        Files.writeString(applied, "extensions.configure<org.gradle.api.tasks.SourceSetContainer> { create(\"changed\") }\n");
        String changed = run(arguments);
        assertTrue(changed.contains("\tchanged\t"), changed);
        assertFalse(changed.contains("\tcustom\t"), changed);
    }

    @Test
    @EnabledIf("supportsCompositeCapture")
    void discoveryCacheTracksIncludedBuildConfiguration() throws Exception {
        var fixture = fixture(false);
        Path included = Files.createDirectories(fixture.root().resolve("included"));
        Files.writeString(included.resolve("settings.gradle"), "rootProject.name = 'included'\n");
        Path build = included.resolve("build.gradle");
        Files.writeString(build, "apply plugin: 'java'\nsourceSets { custom }\n");
        Files.writeString(fixture.root().resolve("settings.gradle"), "\nincludeBuild 'included'\n", StandardOpenOption.APPEND);
        String[] arguments = {"gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv"};
        String first = run(arguments);
        assertTrue(first.contains("\t:included\tcustom\t"), first);
        assertEquals(first, run(arguments));
        Files.writeString(build, "apply plugin: 'java'\nsourceSets { changed }\n");
        String changed = run(arguments);
        assertTrue(changed.contains("\t:included\tchanged\t"), changed);
        assertFalse(changed.contains("\t:included\tcustom\t"), changed);
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedArgumentsFollowProjectPropertiesAndOptionalFileCreation() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), "\nsourceSets.main.java.srcDirs = [findProperty('sourceRoot') ?: 'original']\n", StandardOpenOption.APPEND);
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("original").toString()));
        Path rootProperties = fixture.root().resolve("gradle.properties");
        Files.writeString(rootProperties, "sourceRoot=from-root\n");
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("from-root").toString()));
        Path projectProperties = fixture.app().resolve("gradle.properties");
        Files.writeString(projectProperties, "sourceRoot=from-project\n");
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("from-project").toString()));
        Files.writeString(projectProperties, "sourceRoot=edited\n");
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("edited").toString()));
        Files.delete(projectProperties);
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("from-root").toString()));
        Files.delete(rootProperties);
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("original").toString()));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedArgumentsFollowGradleUserProperties() throws Exception {
        var fixture = fixture(false);
        Path userHome = Files.createDirectories(temporaryDirectory.resolve("Gradle user home"));
        Path wrapper = fixture.root().resolve("gradlew");
        Files.writeString(wrapper, Files.readString(wrapper).replace("export JAVA_HOME=",
                "export GRADLE_USER_HOME=" + shellQuote(userHome.toString()) + "\nexport JAVA_HOME="));
        Files.writeString(fixture.app().resolve("build.gradle"), "\nsourceSets.main.java.srcDirs = [findProperty('sourceRoot') ?: 'original']\n", StandardOpenOption.APPEND);
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("original").toString()));
        Path properties = userHome.resolve("gradle.properties");
        Files.writeString(properties, "sourceRoot=from-user-home\n");
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("from-user-home").toString()));
        Files.delete(properties);
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("original").toString()));
    }

    @Test
    @EnabledIf("detailedSettingsCacheCoverage")
    void cachedArgumentsFollowDefaultVersionCatalog() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\n");
        Path catalog = fixture.root().resolve("gradle/libs.versions.toml");
        Files.createDirectories(catalog.getParent());
        Files.writeString(catalog, "[versions]\nrelease = '11'\n");
        Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.withType(JavaCompile).configureEach { options.release = libs.versions.release.get().toInteger() }\n", StandardOpenOption.APPEND);
        assertTrue(resolve(fixture, "compile", "release").contains("--release\n11\n"));
        assertTrue(run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "-r", "release", "--refresh").contains("--release\n11\n"));
        Files.writeString(catalog, "[versions]\nrelease = '17'\n");
        assertTrue(resolve(fixture, "compile", "release").contains("--release\n17\n"));
    }

    @Test
    @EnabledIf("detailedSettingsCacheCoverage")
    void cachedArgumentsFollowImportedVersionCatalogOutsideTheBuild() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\n");
        Path catalog = temporaryDirectory.resolve("shared-versions.toml");
        Files.writeString(catalog, "[versions]\nrelease = '11'\n");
        Files.writeString(fixture.root().resolve("settings.gradle"), "\ndependencyResolutionManagement { versionCatalogs { tooling { from(files('../shared-versions.toml')) } } }\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.withType(JavaCompile).configureEach { options.release = tooling.versions.release.get().toInteger() }\n", StandardOpenOption.APPEND);
        assertTrue(resolve(fixture, "compile", "release").contains("--release\n11\n"));
        assertTrue(run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "-r", "release", "--refresh").contains("--release\n11\n"));
        Files.writeString(catalog, "[versions]\nrelease = '17'\n");
        assertTrue(resolve(fixture, "compile", "release").contains("--release\n17\n"));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedArgumentsFollowCoreDependencyLocks() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "locked", "1.0", false, "");
        publish(repository, "locked", "2.0", false, "");
        Files.writeString(Files.createDirectories(repository.resolve("fixture/locked")).resolve("maven-metadata.xml"),
                "<metadata><groupId>fixture</groupId><artifactId>locked</artifactId><versioning><versions><version>1.0</version><version>2.0</version></versions></versioning></metadata>");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                dependencies { implementation 'fixture:locked:[1.0,2.0]' }
                dependencyLocking { lockAllConfigurations() }
                configurations.all { resolutionStrategy.cacheDynamicVersionsFor 0, 'seconds' }
                rootProject.file('evaluations.txt') << 'evaluated\\n'
                """);
        Path lock = fixture.app().resolve("gradle.lockfile");
        String state = "fixture:locked:%s=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath\nempty=annotationProcessor,testAnnotationProcessor\n";
        Files.writeString(lock, state.formatted("1.0"));
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("locked-1.0.jar"));
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("locked-1.0.jar"));
        assertEquals(1, Files.readAllLines(fixture.root().resolve("evaluations.txt")).size());
        Files.writeString(lock, state.formatted("2.0"));
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("locked-2.0.jar"));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void rulePinnedVersionsRemainFileDriven() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "pinned", "1.0", false, "");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                dependencies { implementation 'fixture:pinned:1.+' }
                configurations.all {
                    resolutionStrategy.cacheDynamicVersionsFor 0, 'seconds'
                    incoming.beforeResolve {
                        resolutionStrategy.eachDependency { details ->
                            if (details.requested.group == 'fixture') details.useVersion('1.0')
                        }
                    }
                }
                """);
        Path launches = trackGradleInvocations(fixture);
        String first = resolve(fixture, "compile", "class-path,source-path");
        assertTrue(first.contains("pinned-1.0.jar"), first);
        assertEquals(first, resolve(fixture, "compile", "class-path,source-path"));
        assertEquals(1, Files.readAllLines(launches).size());
    }

    @Test
    @EnabledIf("detailedCoverage")
    void dynamicVersionRulesStillExpire() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "redirected", "1.0", false, "");
        Path versions = Files.createDirectories(repository.resolve("fixture/redirected")).resolve("maven-metadata.xml");
        String metadata = "<metadata><groupId>fixture</groupId><artifactId>redirected</artifactId><versioning><versions>%s</versions></versioning></metadata>";
        Files.writeString(versions, metadata.formatted("<version>1.0</version>"));
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                dependencies { implementation 'fixture:redirected:unused' }
                configurations.all {
                    resolutionStrategy.cacheDynamicVersionsFor 0, 'seconds'
                    resolutionStrategy.eachDependency { details ->
                        if (details.requested.group == 'fixture') details.useVersion('1.+')
                    }
                }
                """);
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("redirected-1.0.jar"));
        publish(repository, "redirected", "1.1", false, "");
        Files.writeString(versions, metadata.formatted("<version>1.0</version><version>1.1</version>"));
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("redirected-1.1.jar"));
    }

    @Test
    void cachedArgumentsKeepTheRemainingNativeLifetime() throws Exception {
        checkRemainingNativeLifetime("dynamic");
    }

    @Test
    void changingModulesKeepTheRemainingNativeLifetime() throws Exception {
        checkRemainingNativeLifetime("changing");
    }

    @Test
    @EnabledIf("detailedCoverage")
    void buildscriptSelectionsKeepTheRemainingNativeLifetime() throws Exception {
        checkRemainingNativeLifetime("buildscript");
    }

    @Test
    @EnabledIf("detailedCoverage")
    void settingsBuildscriptSelectionsKeepTheRemainingNativeLifetime() throws Exception {
        checkRemainingNativeLifetime("settings-buildscript");
    }

    private void checkRemainingNativeLifetime(String kind) throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        String artifact = "aged-" + java.util.UUID.randomUUID();
        publish(repository, artifact, "1.0", false, "");
        Files.writeString(repository.resolve("fixture/" + artifact + "/maven-metadata.xml"),
                "<metadata><groupId>fixture</groupId><artifactId>" + artifact
                        + "</artifactId><versioning><versions><version>1.0</version></versions></versioning></metadata>");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                Path file = repository.resolve(exchange.getRequestURI().getPath().substring(1)).normalize();
                if (!file.startsWith(repository) || !Files.isRegularFile(file)) {
                    exchange.sendResponseHeaders(404, -1);
                } else if (exchange.getRequestMethod().equals("HEAD")) {
                    exchange.getResponseHeaders().set("Content-Length", Long.toString(Files.size(file)));
                    exchange.sendResponseHeaders(200, -1);
                } else {
                    exchange.sendResponseHeaders(200, Files.size(file));
                    Files.copy(file, exchange.getResponseBody());
                }
            }
        });
        server.start();
        try {
            String marker = "lifetime-" + java.util.UUID.randomUUID() + ".gradle";
            String repositories = "repositories { maven { url = uri('http://127.0.0.1:%d'); %s } }\n"
                    .formatted(server.getAddress().getPort(), atLeast(6, 0) ? "allowInsecureProtocol = true" : "");
            String policies = """
                    configurations.all {
                        resolutionStrategy.cacheDynamicVersionsFor 3600, 'seconds'
                        resolutionStrategy.cacheChangingModulesFor 3600, 'seconds'
                    }
                    """;
            boolean buildscript = kind.endsWith("buildscript");
            String script = "";
            if (buildscript) {
                script = "buildscript {\n" + repositories + policies
                        + "dependencies { classpath 'fixture:" + artifact + ":1.+' }\n}\n";
                if (kind.equals("settings-buildscript")) {
                    Path settings = fixture.root().resolve("settings.gradle");
                    Files.writeString(settings, script + Files.readString(settings));
                    script = "";
                }
            }
            Files.writeString(fixture.app().resolve("build.gradle"), script + "plugins { id 'java' }\napply from: '" + marker + "'\n");
            if (!buildscript && atLeast(6, 8)) {
                Files.writeString(fixture.root().resolve("settings.gradle"),
                        "\ndependencyResolutionManagement { " + repositories + " }\n", StandardOpenOption.APPEND);
                repositories = "";
            }
            Files.writeString(fixture.app().resolve(marker), (buildscript ? "" : repositories + policies
                    + "dependencies { " + (kind.equals("changing")
                    ? "implementation('fixture:" + artifact + ":1.0') { changing = true }" : "implementation 'fixture:" + artifact + ":1.+'") + " }\n")
                    + "task warmSelection { doLast { configurations.compileClasspath.files } }\n");
            // Gradle 6.6+ can populate its native cache with an older timestamp without sleeping.
            execute(Path.of("sh"), fixture.root().resolve("gradlew").toString(), "--project-dir", fixture.root().toString(),
                    "--quiet", "-Dorg.gradle.internal.test.clockoffset=-1800000", ":app:warmSelection");
            if (supportsConfigurationCache()) {
                Files.writeString(fixture.root().resolve("gradle.properties"),
                        "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\n"
                                + "org.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
            }
            long now = System.currentTimeMillis();
            String captured = resolve(fixture, "compile", "class-path,source-path");
            assertTrue(buildscript ? captured.contains("--source-path") : captured.contains(artifact + "-1.0.jar"), captured);
            assertEquals(captured, run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                    "--source-set", "main", "--classpath", "compile", "-r", "class-path,source-path", "--refresh"));
            Path cache = ModuleRepositorySession.cacheDirectory(System.getProperty("os.name"),
                    Path.of(System.getProperty("user.home")), System.getenv()).resolve("projects");
            int checked = 0;
            try (var entries = Files.walk(cache)) {
                for (Path file : entries.filter(path -> path.toString().endsWith(".properties")).toList()) {
                    if (!Files.readString(file).contains(marker)) continue;
                    var stored = new Properties();
                    try (var input = Files.newInputStream(file)) {
                        stored.load(input);
                    }
                    if (stored.getProperty("valid-until") == null) continue;
                    long remaining = Long.parseLong(stored.getProperty("valid-until")) - now;
                    long expected = atLeast(6, 6) ? 1_800_000 : 3_600_000;
                    assertTrue(Math.abs(remaining - expected) < 300_000,
                            "Expected about " + expected + " ms remaining, got " + remaining + " ms in " + file);
                    checked++;
                }
            }
            assertTrue(checked > 0, "Expected a cached answer for " + marker);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cachedArgumentsRefreshUnlockedDynamicSelections() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "dynamic", "1.0", false, "");
        Path versions = Files.createDirectories(repository.resolve("fixture/dynamic")).resolve("maven-metadata.xml");
        String metadata = "<metadata><groupId>fixture</groupId><artifactId>dynamic</artifactId><versioning><versions>%s</versions></versioning></metadata>";
        Files.writeString(versions, metadata.formatted("<version>1.0</version>"));
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                dependencies { implementation 'fixture:dynamic:1.+' }
                configurations.all { resolutionStrategy.cacheDynamicVersionsFor 0, 'seconds' }
                """);
        if (supportsConfigurationCache()) {
            Files.writeString(fixture.root().resolve("gradle.properties"),
                    "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\n"
                            + "org.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        // A lock file alone does not mean this configuration has active lock coverage.
        Files.writeString(fixture.app().resolve("dependencies.lock"),
                "{\"compileClasspath\":{\"fixture:dynamic\":{\"locked\":\"1.0\"}}}\n");
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("dynamic-1.0.jar"));
        publish(repository, "dynamic", "1.1", false, "");
        Files.writeString(versions, metadata.formatted("<version>1.0</version><version>1.1</version>"));
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("dynamic-1.1.jar"));
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("dynamic-1.1.jar"));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedCompilerArgumentsFollowDynamicTaskClasspathOverrides() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "compiler-path", "1.0", false, "");
        Path versions = Files.createDirectories(repository.resolve("fixture/compiler-path")).resolve("maven-metadata.xml");
        String metadata = "<metadata><groupId>fixture</groupId><artifactId>compiler-path</artifactId><versioning><versions>%s</versions></versioning></metadata>";
        Files.writeString(versions, metadata.formatted("<version>1.0</version>"));
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                configurations { actualCompilerPath }
                dependencies { actualCompilerPath 'fixture:compiler-path:1.+' }
                configurations.actualCompilerPath.resolutionStrategy.cacheDynamicVersionsFor 0, 'seconds'
                configurations.compileClasspath.incoming.beforeResolve { throw new GradleException('Unused classpath') }
                tasks.compileJava { classpath = configurations.actualCompilerPath }
                """);
        Files.writeString(fixture.root().resolve("gradle.properties"),
                "org.gradle.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\n");
        assertTrue(compilerOptions(fixture, "main").contains("compiler-path-1.0.jar"));
        publish(repository, "compiler-path", "1.1", false, "");
        Files.writeString(versions, metadata.formatted("<version>1.0</version><version>1.1</version>"));
        assertTrue(compilerOptions(fixture, "main").contains("compiler-path-1.1.jar"));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void compilerCacheUsesOnlyTheCompilerPathsResolutionPolicy() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "unrelated", "1.0", false, "");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                configurations { unrelated }
                dependencies { unrelated('fixture:unrelated:1.0') { changing = true } }
                configurations.unrelated.resolutionStrategy.cacheChangingModulesFor 0, 'seconds'
                configurations.unrelated.files
                tasks.compileJava { classpath = files(rootProject.file('plain.jar')) }
                """);
        Files.writeString(fixture.root().resolve("gradle.properties"),
                "org.gradle.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\n");
        Path launches = trackGradleInvocations(fixture);
        String first = compilerOptions(fixture, "main");
        assertTrue(first.contains("plain.jar"), first);
        assertEquals(first, compilerOptions(fixture, "main"));
        assertEquals(1, Files.readAllLines(launches).size());
    }

    @Test
    @EnabledIf("detailedCoverage")
    void buildLogicCaptureUsesOnlyNativelyResolvedConfigurations() throws Exception {
        var fixture = fixture(false);
        Path logic = Files.createDirectories(fixture.root().resolve("buildSrc"));
        Files.writeString(logic.resolve("build.gradle"), """
                plugins { id 'java' }
                tasks.compileJava { classpath = files() }
                configurations.compileClasspath.incoming.beforeResolve {
                    throw new GradleException('Unused build-logic compile classpath was resolved')
                }
                """);
        Path source = Files.createDirectories(logic.resolve("src/main/java")).resolve("SourceRoot.java");
        Files.writeString(source, "public class SourceRoot { public static String value() { return \"from-build-logic\"; } }\n");
        Files.writeString(fixture.app().resolve("build.gradle"),
                "\nsourceSets.main.java.srcDirs = [SourceRoot.value()]\n", StandardOpenOption.APPEND);
        String captured = resolve(fixture, "compile", "source-path");
        assertTrue(captured.contains(fixture.app().resolve("from-build-logic").toString()), captured);
    }

    @Test
    @EnabledIf("detailedCoverage")
    void partialCoreLocksLeaveUnlockedSelectionsSubjectToTheirLifetime() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "locked", "1.0", false, "");
        publish(repository, "unlocked", "1.0", false, "");
        Path versions = Files.createDirectories(repository.resolve("fixture/unlocked")).resolve("maven-metadata.xml");
        String metadata = "<metadata><groupId>fixture</groupId><artifactId>unlocked</artifactId><versioning><versions>%s</versions></versioning></metadata>";
        Files.writeString(versions, metadata.formatted("<version>1.0</version>"));
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                dependencies {
                    implementation 'fixture:locked:1.0'
                    implementation 'fixture:unlocked:1.+'
                }
                dependencyLocking {
                    lockAllConfigurations()
                    ignoredDependencies.add('fixture:unlocked')
                }
                configurations.all { resolutionStrategy.cacheDynamicVersionsFor 0, 'seconds' }
                """);
        Files.writeString(fixture.app().resolve("gradle.lockfile"),
                "fixture:locked:1.0=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath\nempty=annotationProcessor,testAnnotationProcessor\n");
        assertTrue(resolve(fixture, "compile", "class-path,source-path").contains("unlocked-1.0.jar"));
        publish(repository, "unlocked", "1.1", false, "");
        Files.writeString(versions, metadata.formatted("<version>1.0</version><version>1.1</version>"));
        String updated = resolve(fixture, "compile", "class-path,source-path");
        assertTrue(updated.contains("unlocked-1.1.jar"), updated);
        assertTrue(updated.contains("locked-1.0.jar"), updated);
    }

    @Test
    @EnabledIf("detailedCoverage")
    void locksDoNotMakeChangingContentsImmutable() throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "changing", "1.0", false, "");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { maven { url = rootProject.file('repository') } }
                dependencies { implementation('fixture:changing:1.0') { changing = true } }
                dependencyLocking { lockAllConfigurations() }
                configurations.all { resolutionStrategy.cacheChangingModulesFor 0, 'seconds' }
                """);
        Files.writeString(fixture.app().resolve("gradle.lockfile"),
                "fixture:changing:1.0=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath\nempty=annotationProcessor,testAnnotationProcessor\n");
        Path launches = trackGradleInvocations(fixture);
        String first = resolve(fixture, "compile", "class-path,source-path");
        assertTrue(first.contains("changing-1.0.jar"), first);
        assertEquals(first, resolve(fixture, "compile", "class-path,source-path"));
        assertEquals(2, Files.readAllLines(launches).size());
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedArgumentsRefreshUnlockedBuildscriptSelections() throws Exception {
        checkBuildscriptSelections(false);
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedArgumentsRefreshUnlockedSettingsBuildscriptSelections() throws Exception {
        checkBuildscriptSelections(true);
    }

    private void checkBuildscriptSelections(boolean settingsScript) throws Exception {
        var fixture = fixture(false);
        Path repository = fixture.root().resolve("repository");
        publish(repository, "build-setup", "1.0", false, "");
        Path versions = Files.createDirectories(repository.resolve("fixture/build-setup")).resolve("maven-metadata.xml");
        String metadata = "<metadata><groupId>fixture</groupId><artifactId>build-setup</artifactId><versioning><versions>%s</versions></versioning></metadata>";
        Files.writeString(versions, metadata.formatted("<version>1.0</version>"));
        String buildscript = """
                buildscript {
                    repositories { maven { url = uri('%s') } }
                    dependencies { classpath 'fixture:build-setup:1.+' }
                    configurations.classpath.resolutionStrategy.cacheDynamicVersionsFor 0, 'seconds'
                }
                """.formatted(repository.toUri());
        String selected = "gradle.ext.fixtureBuildscriptVersion = buildscript.configurations.classpath.resolvedConfiguration.firstLevelModuleDependencies.first().moduleVersion\n";
        if (settingsScript) {
            Path settings = fixture.root().resolve("settings.gradle");
            Files.writeString(settings, buildscript + selected + Files.readString(settings));
        }
        Files.writeString(fixture.app().resolve("build.gradle"),
                (settingsScript ? "" : buildscript) + "plugins { id 'java' }\n"
                        + (settingsScript ? "" : selected)
                        + "sourceSets.main.java.srcDirs = ['selected-' + gradle.ext.fixtureBuildscriptVersion]\n");
        Files.writeString(fixture.root().resolve("gradle.properties"),
                "org.gradle.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\n");
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("selected-1.0").toString()));
        publish(repository, "build-setup", "1.1", false, "");
        Files.writeString(versions, metadata.formatted("<version>1.0</version><version>1.1</version>"));
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("selected-1.1").toString()));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedArgumentsFollowBuildSrcSourcesAndResources() throws Exception {
        var fixture = fixture(false);
        Path launches = trackGradleInvocations(fixture);
        Path logic = Files.createDirectories(fixture.root().resolve("buildSrc"));
        Files.writeString(logic.resolve("build.gradle"), "plugins { id 'java' }\n");
        Path source = Files.createDirectories(logic.resolve("src/main/java")).resolve("SourceRoot.java");
        String code = "public class SourceRoot { public static String value() { return \"%s\"; } }\n";
        Files.writeString(source, code.formatted("first"));
        Files.writeString(fixture.app().resolve("build.gradle"),
                "\nsourceSets.main.java.srcDirs = [SourceRoot.value()]\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.root().resolve("gradle.properties"),
                "org.gradle.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\n");
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("first").toString()));
        Files.writeString(source, code.formatted("second"));
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("second").toString()));
        Path resource = Files.createDirectories(logic.resolve("src/main/resources")).resolve("source-root.txt");
        Files.writeString(resource, "third");
        Files.writeString(source, """
                public class SourceRoot {
                    public static String value() {
                        try (var input = SourceRoot.class.getResourceAsStream("/source-root.txt")) {
                            return new String(input.readAllBytes());
                        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    }
                }
                """);
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("third").toString()));
        Files.writeString(resource, "fourth");
        assertTrue(resolve(fixture, "compile", "source-path").contains(fixture.app().resolve("fourth").toString()));
        // Application edits and build outputs are not build-configuration inputs.
        Files.writeString(Files.createDirectories(fixture.app().resolve("fourth")).resolve("Edited.java"), "class Edited {}\n");
        String stable = resolve(fixture, "compile", "source-path");
        assertEquals(stable, resolve(fixture, "compile", "source-path"));
        assertEquals(4, Files.readAllLines(launches).size());
    }

    @Test
    @EnabledIf("detailedCoverage")
    void cachedArgumentsFollowConfiguredLockFileLocations() throws Exception {
        var fixture = fixture(false);
        // Model the plugin's extension API without downloading a plugin and its dependencies.
        Files.writeString(fixture.app().resolve("build.gradle"), """
                plugins { id 'java' }
                class LockingInputs {
                    String lockFile = 'custom-dependencies.lock'
                    String globalLockFile = 'custom-global.lock'
                }
                extensions.create('dependencyLock', LockingInputs)
                dependencyLocking { lockFile = file('custom-core.lock') }
                ext['dependencyLock.overrideFile'] = 'overrides.json'
                def locations = [file('dependencies.lock'), rootProject.file('global.lock'),
                    file(dependencyLock.lockFile), rootProject.file(dependencyLock.globalLockFile),
                    dependencyLocking.lockFile.get().asFile, rootProject.file(property('dependencyLock.overrideFile'))]
                sourceSets.main.java.srcDirs = locations.findAll { it.exists() }.collect { file(it.text.trim()) }
                """);
        String first = resolve(fixture, "compile", "source-path");
        for (Path path : List.of(fixture.app().resolve("dependencies.lock"), fixture.root().resolve("global.lock"),
                fixture.app().resolve("custom-dependencies.lock"), fixture.root().resolve("custom-global.lock"),
                fixture.app().resolve("custom-core.lock"), fixture.root().resolve("overrides.json"))) {
            Files.writeString(path, "selected-" + path.getFileName());
            String changed = resolve(fixture, "compile", "source-path");
            assertTrue(changed.contains("selected-" + path.getFileName()), path + ": " + changed);
            Files.delete(path);
            assertEquals(first, resolve(fixture, "compile", "source-path"));
        }
    }

    private boolean detailedSettingsCacheCoverage() {
        return gradle.version().equals("7.6.6") || detailedCoverage();
    }

    @Test
    void quietBuildsDoNotAddDiagnosticsToSuccessfulQueries() throws Exception {
        var fixture = fixture(false);
        var output = new StringWriter();
        var error = new StringWriter();
        int status = new Jig().run(new PrintWriter(output, true), new PrintWriter(error, true),
                "gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", "main", "--classpath", "compile", "-r", "source-path");
        assertEquals(0, status, error.toString());
        assertEquals("", error.toString());
        assertTrue(output.toString().contains(fixture.app().resolve("sources/java").toString()), output.toString());
    }

    @Test
    void discoversActualProjectDirectoriesWithoutResolvingDependencies() throws Exception {
        var fixture = fixture(false);
        Path relocated = Files.move(fixture.app(), fixture.root().getParent().resolve("relocated app")).toRealPath();
        Files.writeString(fixture.root().resolve("settings.gradle"),
                "\nproject(':app').projectDir = file('../relocated app')\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.root().resolve("prevent-resolution"), "");
        if (supportsConfigurationCache()) {
            Files.writeString(fixture.root().resolve("gradle.properties"),
                    "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\n"
                            + "org.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        String expected = projectTsv(Map.of(":", fixture.root(), ":app", relocated,
                ":library", fixture.root().resolve("library"), ":plain", fixture.root().resolve("plain")),
                Map.of(":app", List.of("main", "test"), ":library", List.of("main", "test")));
        for (int query = 0; query < 2; query++) {
            assertEquals(expected, run("gradle", "--root-project-dir", fixture.root().toString(),
                    "--list-project-paths", "--format", "tsv"));
        }
        assertFalse(Files.exists(relocated.resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    void projectListingCapturesNativeSourceSetsWithoutPreparingSourcesOrDependencies() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("prevent-resolution"), "");
        Files.writeString(fixture.app().resolve("build.gradle"), "\nsourceSets { integrationTest }\n", StandardOpenOption.APPEND);
        if (supportsLazyTasks()) {
            Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.named('compileIntegrationTestJava').configure { throw new GradleException('compiler realized') }\n", StandardOpenOption.APPEND);
        }
        if (supportsConfigurationCache()) {
            Files.writeString(fixture.root().resolve("gradle.properties"),
                    "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\n"
                            + "org.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        var expected = new ArrayList<String>();
        expected.add(fixture.root() + "\t:\t\t");
        expected.add(fixture.root().resolve("plain") + "\t:plain\t\t");
        for (String project : List.of(":app", ":library")) {
            Path location = project.equals(":app") ? fixture.app() : fixture.root().resolve("library");
            List<String> sourceSets = project.equals(":app") ? List.of("main", "test", "integrationTest") : List.of("main", "test");
            for (String sourceSet : sourceSets) {
                for (String classpath : List.of("compile", "runtime")) {
                    expected.add(location + "\t" + project + "\t" + sourceSet + "\t" + classpath);
                }
            }
        }
        for (int query = 0; query < 2; query++) {
            assertEquals(expected.stream().sorted().toList(),
                    run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv")
                            .lines().toList());
        }
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    @EnabledIf("eagerTaskCoverage")
    void contextListingConfiguresAllProjectsWhenConfigurationOnDemandIsEnabled() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("prevent-resolution"), "");
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configureondemand=true\n");
        String listing = run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv");
        assertTrue(listing.contains(fixture.app() + "\t:app\tmain\tcompile\n"), listing);
        assertTrue(listing.contains(fixture.root().resolve("library") + "\t:library\ttest\truntime\n"), listing);
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    void capturesSelectedBuildWithoutRejectingIncludedBuildsOrBuildSrc() throws Exception {
        var fixture = fixture(false);
        Path included = Files.createDirectories(fixture.root().resolve("included-library"));
        Files.createDirectories(included.resolve("child"));
        Files.writeString(included.resolve("settings.gradle"), "rootProject.name = 'included-library'\ninclude 'child'\n");
        Files.writeString(included.resolve("child/build.gradle"), "apply plugin: 'java'\n");
        Files.writeString(included.resolve("build.gradle"), "apply plugin: 'java'\ngroup = 'example'\nversion = '1.0'\n");
        Path source = Files.createDirectories(included.resolve("src/main/java/included"));
        Files.writeString(source.resolve("Library.java"), "package included; public class Library {}\n");
        Files.writeString(fixture.root().resolve("settings.gradle"), "\nincludeBuild 'included-library'\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.app().resolve("build.gradle"), "\ndependencies { implementation 'example:included-library:1.0' }\n", StandardOpenOption.APPEND);
        Path buildSrc = Files.createDirectories(fixture.root().resolve("buildSrc"));
        Files.writeString(buildSrc.resolve("build.gradle"), "apply plugin: 'java'\n");
        // Gradle 6.6's configuration cache does not support composite builds.
        if (atLeast(6, 8)) {
            Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        if (!supportsCompositeCapture()) {
            var error = new StringWriter();
            assertEquals(1, new Jig().run(new PrintWriter(new StringWriter()), new PrintWriter(error),
                    "gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths"), error.toString());
            assertTrue(error.toString().contains("Composite discovery requires Gradle 4.0 or later"), error.toString());
            // Native dependencies still work; only composite capture is unavailable.
            String captured = resolve(fixture, "compile", "class-path,source-path");
            assertTrue(captured.contains(included.resolve("build/libs/included-library-1.0.jar").toString()), captured);
            return;
        }
        assertEquals(List.of(":", ":app", ":included-library", ":included-library:child", ":library", ":plain"),
                run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths").lines().toList());
        String contexts = run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv");
        assertTrue(contexts.contains(included + "\t:included-library\tmain\tcompile\n"), contexts);
        assertTrue(contexts.contains(included.resolve("child") + "\t:included-library:child\ttest\truntime\n"), contexts);
        assertFalse(contexts.contains("\t:buildSrc\t"), contexts);
        assertEquals(contexts, run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv"));
        assertEquals(List.of("main", "test"), run("gradle", "--root-project-dir", fixture.root().toString(),
                "--project-path", ":included-library", "--list-source-sets").lines().toList());
        String includedSources = run("gradle", "--root-project-dir", fixture.root().toString(),
                "--project-path", ":included-library", "--source-set", "main", "--classpath", "compile", "-r", "source-path");
        assertTrue(includedSources.contains(included.resolve("src/main/java").toString()), includedSources);
        assertFalse(includedSources.contains(fixture.app().resolve("sources/java").toString()), includedSources);
        assertEquals(List.of("main", "test"), run("gradle", "--root-project-dir", fixture.root().toString(),
                "--project-path", ":included-library:child", "--list-source-sets").lines().toList());
        String captured = resolve(fixture, "compile", "class-path,source-path");
        assertTrue(captured.contains(included.resolve("build/libs/included-library-1.0.jar").toString()), captured);
        assertTrue(Files.isRegularFile(included.resolve(classesDirectory() + "/included/Library.class")));
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
        assertEquals(captured, resolve(fixture, "compile", "class-path,source-path"));
    }

    @Test
    @EnabledIf("supportsNamedCompositeCapture")
    void discoversAndSelectsRenamedNestedIncludedBuilds() throws Exception {
        var fixture = fixture(false);
        Path outer = Files.createDirectories(fixture.root().resolve("outer"));
        Path inner = Files.createDirectories(outer.resolve("inner"));
        Files.writeString(fixture.root().resolve("settings.gradle"), "\nincludeBuild('outer') { name = 'tools' }\n", StandardOpenOption.APPEND);
        Files.writeString(outer.resolve("settings.gradle"), "rootProject.name = 'outer'\ninclude 'plugin'\nincludeBuild('inner') { name = 'support' }\n");
        Files.createDirectories(outer.resolve("plugin"));
        Files.writeString(outer.resolve("plugin/build.gradle"), "apply plugin: 'java'\n");
        Files.writeString(inner.resolve("settings.gradle"), "rootProject.name = 'inner'\n");
        Files.writeString(inner.resolve("build.gradle"), "apply plugin: 'java'\n");
        if (atLeast(6, 8)) {
            Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        String discovered = run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths");
        // Gradle 6/7 flatten nested build identities; newer versions retain nesting.
        String nested = atLeast(8, 0) ? ":tools:support" : ":support";
        var expected = new ArrayList<>(List.of(":", ":app", ":library", ":plain", ":tools", ":tools:plugin"));
        expected.add(nested);
        assertEquals(expected.stream().sorted().toList(), discovered.lines().toList());
        String directories = projectTsv(Map.of(":", fixture.root(), ":app", fixture.app(),
                ":library", fixture.root().resolve("library"), ":plain", fixture.root().resolve("plain"),
                ":tools", outer, ":tools:plugin", outer.resolve("plugin"), nested, inner),
                Map.of(":app", List.of("main", "test"), ":library", List.of("main", "test"),
                        ":tools:plugin", List.of("main", "test"), nested, List.of("main", "test")));
        String contexts = run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv");
        assertEquals(directories, contexts);
        assertTrue(contexts.contains(inner + "\t" + nested + "\tmain\tcompile\n"), contexts);
        assertTrue(contexts.contains(outer.resolve("plugin") + "\t:tools:plugin\ttest\truntime\n"), contexts);
        assertEquals(contexts, run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv"));
        String sources = run("gradle", "--root-project-dir", fixture.root().toString(),
                "--project-path", nested, "--source-set", "main", "--classpath", "compile", "-r", "source-path");
        assertTrue(sources.contains(inner.resolve("src/main/java").toString()), sources);
        assertEquals(sources, run("gradle", "--root-project-dir", fixture.root().toString(),
                "--project-path", nested, "--source-set", "main", "--classpath", "compile", "-r", "source-path"));
        assertEquals(List.of("main", "test"), run("gradle", "--root-project-dir", fixture.root().toString(),
                "--project-path", ":tools:plugin", "--list-source-sets").lines().toList());
    }

    @Test
    @EnabledIf("supportsConfigurationCache")
    void resolvesIncludedBuildLogicAlreadyCompiledToConfigureTheMainBuild() throws Exception {
        var fixture = fixture(false);
        Path included = Files.createDirectories(fixture.root().resolve("build-logic"));
        Files.writeString(included.resolve("settings.gradle"), "rootProject.name = 'build-logic'\n");
        Files.writeString(included.resolve("build.gradle"), """
                plugins { id 'java' }
                group = 'fixture'
                version = '1.0'
                dependencies { compileOnly gradleApi() }
                """);
        Path descriptors = Files.createDirectories(included.resolve("src/main/resources/META-INF/gradle-plugins"));
        Files.writeString(descriptors.resolve("fixture.build-setup.properties"), "implementation-class=buildlogic.BuildSetup\n");
        Path sources = Files.createDirectories(included.resolve("src/main/java/buildlogic"));
        Files.writeString(sources.resolve("BuildSetup.java"), """
                package buildlogic;
                import org.gradle.api.Plugin;
                import org.gradle.api.Project;
                public class BuildSetup implements Plugin<Project> {
                    public void apply(Project project) {
                        project.getExtensions().getExtraProperties().set("fixtureSourceRoot", "from-plugin");
                    }
                }
                """);
        Path settings = fixture.root().resolve("settings.gradle");
        Files.writeString(settings, "\nincludeBuild 'build-logic'\n", StandardOpenOption.APPEND);
        Path build = fixture.root().resolve("build.gradle");
        Files.writeString(build, "buildscript { dependencies { classpath 'fixture:build-logic:1.0' } }\napply plugin: 'fixture.build-setup'\n"
                + Files.readString(build));
        if (atLeast(6, 8)) {
            Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        String captured = run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":build-logic",
                "--source-set", "main", "--classpath", "compile", "-r", "class-path,source-path");
        assertTrue(Files.isRegularFile(included.resolve("build/classes/java/main/buildlogic/BuildSetup.class")));
        assertTrue(captured.contains(included.resolve("src/main/java").toString()), captured);
        assertFalse(captured.contains(included.resolve("build/classes/java/main").toString()), captured);
        assertEquals(captured, run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":build-logic",
                "--source-set", "main", "--classpath", "compile", "-r", "class-path,source-path"));
        if (detailedCoverage()) {
            Files.writeString(fixture.app().resolve("build.gradle"),
                    "\nsourceSets.main.java.srcDirs = [rootProject.property('fixtureSourceRoot')]\n", StandardOpenOption.APPEND);
            String first = resolve(fixture, "compile", "source-path");
            assertTrue(first.contains(fixture.app().resolve("from-plugin").toString()), first);
            Path plugin = sources.resolve("BuildSetup.java");
            Files.writeString(plugin, Files.readString(plugin).replace("from-plugin", "changed-plugin"));
            String changed = resolve(fixture, "compile", "source-path");
            assertTrue(changed.contains(fixture.app().resolve("changed-plugin").toString()), changed);
            assertEquals(changed, resolve(fixture, "compile", "source-path"));
        }
    }

    @Test
    void resolvesClasspathSpecificPathsAndMaterializesDependencyOutputs() throws Exception {
        var fixture = fixture(false);
        String compile = resolve(fixture, "compile", "class-path,source-path");
        assertTrue(compile.contains("compile only.jar"), compile);
        assertTrue(compile.contains("shared.jar"), compile);
        assertTrue(compile.contains("library/" + classesDirectory()), compile);
        assertFalse(compile.contains("runtime only.jar"), compile);
        assertTrue(Files.isRegularFile(fixture.root().resolve("library/" + classesDirectory() + "/lib/Library.class")));
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
        String runtime = resolve(fixture, "runtime", "class-path");
        assertTrue(runtime.contains("runtime only.jar"), runtime);
        assertTrue(runtime.contains("shared.jar"), runtime);
        assertFalse(runtime.contains("compile only.jar"), runtime);
        assertTrue(Files.isRegularFile(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
    }

    @Test
    void binaryPathsDelegateSelectedCompilationButSourcePathsLeaveItToTheCaller() throws Exception {
        var fixture = fixture(false);
        if (supportsConfigurationCache()) {
            Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        String sources = resolve(fixture, "runtime", "class-path,source-path");
        assertTrue(Files.isRegularFile(fixture.root().resolve("library/" + classesDirectory() + "/lib/Library.class")));
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
        assertFalse(sources.contains(fixture.app().resolve(classesDirectory()).toString()), sources);
        // Module sources are not an equivalent source view for an unnamed set.
        String binaries = resolve(fixture, "compile", "class-path,module-source-path");
        assertTrue(Files.isRegularFile(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
        assertTrue(binaries.contains(fixture.app().resolve(classesDirectory()).toString()), binaries);
        Files.delete(fixture.app().resolve(classesDirectory() + "/app/Main.class"));
        assertEquals(sources, resolve(fixture, "runtime", "class-path,source-path"));
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
        assertFalse(Files.exists(fixture.app().resolve("build/test-results")));
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void resolvesModuleOptionsThatComposeWithJavacAndJava() throws Exception {
        var fixture = fixture(true);
        Path options = temporaryDirectory.resolve("compile.args");
        run(
                "gradle",
                "--root-project-dir",
                fixture.root().toString(),
                "--project-path",
                ":app",
                "--source-set", "main", "--classpath",
                "compile",
                "-r",
                "module-path,class-path,module-source-path,module,release",
                "-w",
                options.toString());
        String captured = Files.readString(options);
        assertTrue(captured.contains("--module-path\n"), captured);
        assertTrue(captured.contains("--class-path\n"), captured);
        assertTrue(captured.contains("app.mod=" + fixture.app().resolve("sources/java")), captured);
        assertTrue(captured.contains("--module\napp.mod"), captured);
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
        Path compiled = temporaryDirectory.resolve("compiled");
        execute("javac", "@" + options, "-d", compiled.toString());
        assertTrue(Files.isRegularFile(compiled.resolve("app.mod/module-info.class")));
        Path runtimeOptions = temporaryDirectory.resolve("runtime.args");
        run(
                "gradle",
                "--root-project-dir",
                fixture.root().toString(),
                "--project-path",
                ":app",
                "--source-set", "main", "--classpath",
                "runtime",
                "-r",
                "module-path,class-path,module=main",
                "-w",
                runtimeOptions.toString());
        String runtime = Files.readString(runtimeOptions);
        assertTrue(runtime.contains("--module\napp.mod/app.Main"), runtime);
        assertEquals("hello", execute("java", "@" + runtimeOptions).strip());
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void moduleBinaryPathsRequireTheCorrespondingModuleSourceOption() throws Exception {
        var fixture = fixture(true);
        String binaries = resolve(fixture, "compile", "module-path,source-path");
        assertTrue(Files.isRegularFile(fixture.app().resolve(classesDirectory() + "/module-info.class")));
        assertTrue(binaries.contains(fixture.app().resolve(classesDirectory()).toString()), binaries);
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void generalResolutionDelegatesModuleDetectionForCompileAndRuntimeAcrossCacheReplay() throws Exception {
        var fixture = fixture(true);
        Path explicit = fixture.root().resolve("explicit.jar");
        Path multiRelease = fixture.root().resolve("multi-release.jar");
        Path notMultiRelease = fixture.root().resolve("not-multi-release.jar");
        Path exploded = moduleClasses("exploded.mod");
        moduleJar(explicit, Files.readAllBytes(moduleClasses("explicit.mod").resolve("module-info.class")), false, false);
        moduleJar(multiRelease, Files.readAllBytes(moduleClasses("multirelease.mod").resolve("module-info.class")), true, true);
        moduleJar(notMultiRelease, Files.readAllBytes(moduleClasses("unmarked.mod").resolve("module-info.class")), true, false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        Files.writeString(fixture.root().resolve("build.gradle"), "\nrootProject.file('evaluations.txt') << 'evaluated\\n'\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                dependencies {
                    implementation files(rootProject.file('explicit.jar'), rootProject.file('multi-release.jar'),
                        rootProject.file('not-multi-release.jar'), rootProject.file('missing.jar'), '%s')
                }
                """.formatted(exploded), StandardOpenOption.APPEND);
        for (String classpath : List.of("compile", "runtime")) {
            String captured = resolve(fixture, classpath, "class-path,module-path");
            assertEquals(captured, resolve(fixture, classpath, "class-path,module-path"));
            List<String> lines = captured.lines().toList();
            String plain = lines.get(lines.indexOf("--class-path") + 1);
            String modular = lines.get(lines.indexOf("--module-path") + 1);
            assertEquals("\"" + fixture.root().resolve("plain.jar") + System.getProperty("path.separator") + notMultiRelease + "\"", plain);
            for (Path module : List.of(explicit, multiRelease, exploded, fixture.root().resolve("shared.jar"))) {
                assertTrue(modular.contains(module.toString()), captured);
            }
            assertFalse(modular.contains(notMultiRelease.toString()), captured);
            assertFalse(captured.contains("missing.jar"), captured);
        }
        assertEquals(2, Files.readAllLines(fixture.root().resolve("evaluations.txt")).size());
        for (String classpath : List.of("compile", "runtime")) {
            // Runtime resolution builds the selected output, so leave compilation
            // modular while disabling inference on the run task itself.
            Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.compileJava.modularity.inferModulePath = "
                    + classpath.equals("runtime") + "\ntasks.run.modularity.inferModulePath = false\n", StandardOpenOption.APPEND);
            String captured = resolve(fixture, classpath, "class-path,module-path" + (classpath.equals("compile") ? ",module-source-path" : ""));
            assertFalse(captured.contains("--module-path\n"), captured);
            for (Path binary : List.of(explicit, multiRelease, notMultiRelease, exploded)) {
                assertTrue(captured.contains(binary.toString()), captured);
            }
        }
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void respectsDisabledModulePathInference() throws Exception {
        var fixture = fixture(true);
        Files.writeString(fixture.app().resolve("build.gradle"), "\njava.modularity.inferModulePath = false\n",
                StandardOpenOption.APPEND);
        String capture = resolve(fixture, "compile", "module-path,class-path,module,module-source-path");
        assertTrue(capture.contains("--class-path\n"), capture);
        assertFalse(capture.contains("--module-path\n"), capture);
        assertFalse(capture.contains("--module\n"), capture);
    }

    @Test
    @EnabledIf("detailedReleaseCoverage")
    void capturesEffectiveReleaseWithoutConflictingSourceAndTargetOptions() throws Exception {
        var fixture = fixture(false);
        String capture = resolve(fixture, "compile", "release,source,target");
        String expected = "--release\n" + javaRelease() + "\n";
        assertEquals(expected, capture);
        Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.compileJava { options.release = null; options.compilerArgs += ['--release', '" + javaRelease() + "'] }\n",
                StandardOpenOption.APPEND);
        assertEquals(expected, resolve(fixture, "compile", "release,source,target"));
    }

    @Test
    @EnabledIf("detailedArgumentProviderCoverage")
    void materializesAnnotationProcessorDependenciesWithoutCompilingTheSelectedProject() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), "\ndependencies { annotationProcessor project(':library') }\n",
                StandardOpenOption.APPEND);
        String capture = resolve(fixture, "compile", "processor-path");
        assertTrue(capture.contains("library/build/libs/library.jar"), capture);
        assertTrue(Files.isRegularFile(fixture.root()
                .resolve("library/build/libs/library.jar")));
        assertFalse(Files.exists(fixture.app()
                .resolve("build/classes/java/main/app/Main.class")));
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void runtimeModuleInferenceUsesTheRunTasksConfiguration() throws Exception {
        var fixture = fixture(true);
        Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.run { modularity.inferModulePath = false }\n",
                java.nio.file.StandardOpenOption.APPEND);
        String capture = resolve(fixture, "runtime", "class-path,module-path,module=main");
        assertTrue(capture.contains("--class-path\n"), capture);
        assertFalse(capture.contains("--module-path\n"), capture);
        assertFalse(capture.contains("--module\n"), capture);
    }

    @Test
    @EnabledIf("detailedArgumentProviderCoverage")
    void capturesArgumentProvidersAndApplicationMetadata() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                tasks.compileJava.options.compilerArgumentProviders.add(new CommandLineArgumentProvider() {
                    Iterable<String> asArguments() { return ['--add-exports', 'java.base/java.lang=ALL-UNNAMED'] }
                })
                tasks.run.jvmArgumentProviders.add(new CommandLineArgumentProvider() {
                    Iterable<String> asArguments() { return ['--add-opens', 'java.base/java.lang=ALL-UNNAMED'] }
                })
                """, java.nio.file.StandardOpenOption.APPEND);
        assertEquals("--main-class\napp.Main\n--add-exports\njava.base/java.lang=ALL-UNNAMED\n",
                resolve(fixture, "compile", "main-class,add-exports"));
        assertEquals("--add-opens\njava.base/java.lang=ALL-UNNAMED\n",
                resolve(fixture, "runtime", "add-opens"));
    }

    @Test
    @EnabledIf("detailedLazyTaskCoverage")
    void sourceDiscoveryDoesNotRealizeCompileRunOrUnrelatedTasks() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                tasks.named('compileJava').configure { throw new GradleException('compileJava was realized') }
                tasks.register('unrelated') { throw new GradleException('unrelated task was realized') }
                """ + (atLeast(5, 0) ? "tasks.named('run').configure { throw new GradleException('run was realized') }\n" : ""), StandardOpenOption.APPEND);
        assertEquals("main\ntest\n", run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--list-source-sets"));
        assertFalse(Files.exists(fixture.app().resolve("build")));
    }

    @Test
    @EnabledIf("detailedLazyTaskCoverage")
    void sourceQueriesReadLateSourceDirectoriesWithoutCompilingOrRealizingUnrelatedTasks() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                tasks.named('compileJava').configure { doFirst { throw new GradleException('compileJava was executed') } }
                tasks.register('unrelated') { throw new GradleException('unrelated task was realized') }
                afterEvaluate { sourceSets.main.java.srcDirs = ['late/sources'] }
                """ + (atLeast(5, 0) ? "tasks.named('run').configure { throw new GradleException('run was realized') }\n" : ""), StandardOpenOption.APPEND);
        String capture = resolve(fixture, "compile", "source-path");
        assertTrue(capture.contains(fixture.app().resolve("late/sources").toString()), capture);
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    @EnabledIf("detailedConfigurationCacheCoverage")
    void reusesConfigurationCacheForDiscoveryAndSourceSetClasspathsAndInvalidatesChangedConfiguration() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        Files.writeString(fixture.root().resolve("build.gradle"), """
                rootProject.file('evaluations.txt') << 'evaluated\\n'
                """, StandardOpenOption.APPEND);
        // Cached answers skip Gradle; refresh delegates producer checks to Gradle.
        var discoveries = List.of(
                new String[] {"gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths"},
                new String[] {"gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths", "--format", "tsv"},
                new String[] {"gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--list-source-sets"});
        for (String[] discovery : discoveries) {
            assertEquals(run(discovery), run(discovery));
        }
        var sourceSets = List.of("main", "test");
        var classpaths = List.of("compile", "runtime");
        for (String sourceSet : sourceSets) {
            for (String classpath : classpaths) {
                String first = resolve(fixture, sourceSet, classpath, "class-path,source-path,release,main-class");
                String second = resolve(fixture, sourceSet, classpath, "main-class,release,source-path,class-path");
                assertEquals(first, second);
                assertEquals(sourceSet.equals("main"), first.contains("--main-class"), first);
            }
        }
        Path evaluations = fixture.root().resolve("evaluations.txt");
        int expectedEvaluations = 2;
        assertEquals(expectedEvaluations, Files.readAllLines(evaluations).size(), Files.readString(evaluations));
        Path compiled = fixture.app().resolve("build/classes/java/main/app/Main.class");
        assertFalse(Files.exists(compiled));
        resolve(fixture, "test", "runtime", "class-path,source-path,release,main-class");
        assertFalse(Files.exists(compiled));
        run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--source-set", "main",
                "--classpath", "compile", "-r", "class-path,source-path,release,main-class", "--refresh");
        assertFalse(Files.exists(compiled));
        assertEquals(expectedEvaluations, Files.readAllLines(evaluations).size());
        Files.writeString(fixture.app().resolve("build.gradle"), "\nsourceSets.main.java.srcDirs += ['changed/sources']\n", StandardOpenOption.APPEND);
        String changed = resolve(fixture, "compile", "class-path,source-path,release,main-class");
        assertTrue(changed.contains(fixture.app().resolve("changed/sources").toString()), changed);
        assertEquals(expectedEvaluations + 1, Files.readAllLines(evaluations).size());
    }

    @Test
    @EnabledIf("eagerTaskCoverage")
    void configurationOnDemandEvaluatesOnlyTheSelectedProjectAndRequiredDependencies() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configureondemand=true\n");
        Files.writeString(fixture.root().resolve("plain/build.gradle"), "throw new GradleException('unrelated project was evaluated')\n");
        String capture = resolve(fixture, "compile", "class-path");
        assertTrue(capture.contains("library/" + classesDirectory()), capture);
        Files.delete(fixture.root().resolve("plain/build.gradle"));
        String projects = run("gradle", "--root-project-dir", fixture.root().toString(), "--list-project-paths");
        assertTrue(projects.contains(":plain"), projects);
    }

    @Test
    @EnabledIf("detailedConfigurationCacheCoverage")
    void argumentProvidersRemainLazyAndRetainProducerDependenciesOnCacheReplay() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                abstract class GenerateArguments extends DefaultTask {
                    @OutputFile abstract org.gradle.api.file.RegularFileProperty getDestination()
                    @TaskAction void generate() {
                        def file = destination.get().asFile
                        file.parentFile.mkdirs()
                        file.text = 'java.base/java.lang=ALL-UNNAMED'
                    }
                }
                class ArgumentsFromFile implements CommandLineArgumentProvider {
                    @InputFile @PathSensitive(PathSensitivity.NONE)
                    org.gradle.api.provider.Provider<org.gradle.api.file.RegularFile> input
                    Iterable<String> asArguments() { return ['--add-exports', input.get().asFile.text] }
                }
                def producer = tasks.register('generateArguments', GenerateArguments) {
                    destination = layout.buildDirectory.file('generated-arguments.txt')
                }
                tasks.named('compileJava').configure {
                    options.compilerArgumentProviders.add(new ArgumentsFromFile(input: producer.flatMap { it.destination }))
                }
                """, StandardOpenOption.APPEND);
        String first = resolve(fixture, "compile", "add-exports");
        assertEquals("--add-exports\njava.base/java.lang=ALL-UNNAMED\n", first);
        assertFalse(Files.exists(fixture.app().resolve("build/classes/java/main/app/Main.class")));
        Path generated = fixture.app().resolve("build/generated-arguments.txt");
        Files.delete(generated);
        assertEquals(first, resolve(fixture, "compile", "add-exports"));
        assertFalse(Files.exists(generated));
        assertEquals(first, run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--source-set", "main",
                "--classpath", "compile", "-r", "add-exports", "--refresh"));
        assertTrue(Files.isRegularFile(generated));
    }

    @Test
    @EnabledIf("detailedLazyTaskCoverage")
    void discoversSourceSetsWithoutRealizingCompilationTasks() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                sourceSets { integrationTest {} }
                tasks.named('compileJava').configure { throw new GradleException('main compilation realized') }
                tasks.named('compileTestJava').configure { throw new GradleException('test compilation realized') }
                tasks.named('compileIntegrationTestJava').configure { throw new GradleException('custom compilation realized') }
                """, StandardOpenOption.APPEND);
        String sourceSets = run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--list-source-sets");
        assertEquals("integrationTest\nmain\ntest\n", sourceSets);
        assertFalse(Files.exists(fixture.app().resolve("build")));
    }

    @Test
    void attachesCustomSourceSetSourcesThroughRelocatedOutputs() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                sourceSets {
                    support { java.srcDirs = ['support sources'] }
                    checks {
                        java.srcDirs = ['check sources']
                        compileClasspath += sourceSets.support.output
                        runtimeClasspath += sourceSets.support.output
                    }
                }
                """ + (atLeast(6, 1)
                        ? "tasks.compileSupportJava.destinationDirectory = layout.projectDirectory.dir('relocated/support classes')\n"
                        : "tasks.compileSupportJava.destinationDir = file('relocated/support classes')\n"), StandardOpenOption.APPEND);
        Path support = Files.createDirectories(fixture.app().resolve("support sources"));
        Files.writeString(support.resolve("Support.java"), "public class Support {}\n");
        Path checks = Files.createDirectories(fixture.app().resolve("check sources"));
        Files.writeString(checks.resolve("Check.java"), "public class Check { Support support; }\n");
        for (String classpath : List.of("compile", "runtime")) {
            String source = resolve(fixture, "checks", classpath, "source-path");
            assertTrue(source.contains(support.toString()), source);
            assertTrue(source.contains(checks.toString()), source);
        }
        assertFalse(Files.exists(fixture.app().resolve("relocated")));
        assertFalse(Files.exists(fixture.app().resolve("build")));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void resolvesTestAndCustomSourceSetsWithoutLeakingMainApplicationMetadata() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                sourceSets {
                    test.java.srcDirs = ['tests/java']
                    integrationTest {
                        java.srcDirs = ['integration/java']
                        compileClasspath += sourceSets.main.output + configurations.testCompileClasspath
                        runtimeClasspath += sourceSets.main.output + configurations.testRuntimeClasspath
                    }
                }
                dependencies {
                    testCompileOnly files(rootProject.file('test compile only.jar'))
                    testRuntimeOnly files(rootProject.file('test runtime only.jar'))
                }
                tasks.compileIntegrationTestJava { options.encoding = 'ISO-8859-1' }
                tasks.run.jvmArgs = ['--add-opens', 'java.base/java.lang=ALL-UNNAMED']
                """, StandardOpenOption.APPEND);
        jar(fixture.root().resolve("test compile only.jar"), null);
        jar(fixture.root().resolve("test runtime only.jar"), null);
        for (String root : List.of("tests/java", "integration/java")) {
            Files.createDirectories(fixture.app().resolve(root));
            Files.writeString(fixture.app().resolve(root).resolve("Case.java"), "public class Case { app.Main main; }\n");
        }
        for (String name : List.of("test", "integrationTest")) {
            String compile = resolve(fixture, name, "compile", "class-path,source-path,encoding");
            String source = name.equals("test") ? "tests/java" : "integration/java";
            String output = name.equals("test") ? "test" : "integrationTest";
            assertTrue(compile.contains(fixture.app().resolve(source).toString()), compile);
            assertTrue(compile.contains("test compile only.jar"), compile);
            assertFalse(compile.contains("test runtime only.jar"), compile);
            Path selectedOutput = fixture.app().resolve(classesDirectory().replace("main", output) + "/Case.class");
            assertFalse(Files.exists(selectedOutput));
            if (name.equals("integrationTest")) {
                assertTrue(compile.contains("ISO-8859-1"), compile);
            }
            String runtime = resolve(fixture, name, "runtime", "class-path,main-class,add-opens");
            assertTrue(runtime.contains("test runtime only.jar"), runtime);
            assertFalse(runtime.contains("test compile only.jar"), runtime);
            assertFalse(runtime.contains("--main-class"), runtime);
            assertFalse(runtime.contains("--add-opens"), runtime);
            assertTrue(Files.isRegularFile(selectedOutput));
        }
    }

    @Test
    @EnabledIf("detailedConfigurationCacheCoverage")
    void generatedSourceProducersRemainLazyAndRunOnConfigurationCacheReplay() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                abstract class GenerateSources extends DefaultTask {
                    @Input String className = 'Generated'
                    @OutputDirectory abstract org.gradle.api.file.DirectoryProperty getDestination()
                    @TaskAction void generate() {
                        def file = new File(destination.get().asFile, className + '.java')
                        file.parentFile.mkdirs()
                        file.text = 'public class ' + className + ' {}'
                    }
                }
                def generator = tasks.register('generateSources', GenerateSources) {
                    destination = layout.buildDirectory.dir('generated/custom')
                }
                def mainGenerator = tasks.register('generateMainSources', GenerateSources) {
                    className = 'GeneratedMain'
                    destination = layout.buildDirectory.dir('generated/main')
                }
                sourceSets.test.java.srcDir(generator.flatMap { it.destination })
                sourceSets.main.java.srcDir(mainGenerator.flatMap { it.destination })
                tasks.named('compileTestJava').configure {
                    rootProject.file('test-compiler-realized').text = ''
                    doFirst { throw new GradleException('test compiler was executed') }
                }
                """, StandardOpenOption.APPEND);
        run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--list-source-sets");
        Path generated = fixture.app().resolve("build/generated/custom/Generated.java");
        Path generatedMain = fixture.app().resolve("build/generated/main/GeneratedMain.java");
        assertFalse(Files.exists(fixture.root().resolve("test-compiler-realized")));
        assertFalse(Files.exists(generated));
        assertFalse(Files.exists(generatedMain));
        String first = resolve(fixture, "test", "compile", "source-path");
        assertTrue(first.contains(generated.getParent().toString()), first);
        assertTrue(first.contains(generatedMain.getParent().toString()), first);
        assertTrue(first.contains(fixture.app().resolve("sources/java").toString()), first);
        assertTrue(Files.isRegularFile(generated));
        assertTrue(Files.isRegularFile(generatedMain));
        Files.delete(generated);
        Files.delete(generatedMain);
        assertEquals(first, resolve(fixture, "test", "compile", "source-path"));
        assertFalse(Files.exists(generated));
        assertFalse(Files.exists(generatedMain));
        assertEquals(first, run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--source-set", "test",
                "--classpath", "compile", "-r", "source-path", "--refresh"));
        assertTrue(Files.isRegularFile(generated));
        assertTrue(Files.isRegularFile(generatedMain));
        assertFalse(Files.exists(fixture.app().resolve("build/classes/java/test")));
        assertFalse(Files.exists(fixture.app().resolve("build/classes/java/main")));
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void generatedModuleDescriptorsControlSourceSelectionAcrossCacheReplay() throws Exception {
        var fixture = fixture(true);
        Files.delete(fixture.app().resolve("sources/java/module-info.java"));
        Files.writeString(fixture.app().resolve("sources/java/app/Main.java"), "not Java; selected compilation must not run\n");
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                abstract class GenerateModule extends DefaultTask {
                    @OutputDirectory abstract org.gradle.api.file.DirectoryProperty getDestination()
                    @TaskAction void generate() {
                        def file = new File(destination.get().asFile, 'module-info.java')
                        file.parentFile.mkdirs()
                        file.text = 'module app.mod { requires lib.mod; }'
                    }
                }
                def generator = tasks.register('generateModule', GenerateModule) {
                    destination = layout.buildDirectory.dir('generated/module')
                }
                sourceSets.main.java.srcDir(generator.flatMap { it.destination })
                """, StandardOpenOption.APPEND);
        Path descriptor = fixture.app().resolve("build/generated/module/module-info.java");
        String first = resolve(fixture, "compile", "class-path,module-path,module-source-path,module");
        assertTrue(first.contains("app.mod="), first);
        assertTrue(first.contains(descriptor.getParent().toString()), first);
        assertFalse(first.contains(fixture.app().resolve(classesDirectory()).toString()), first);
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory())));
        Files.delete(descriptor);
        assertEquals(first, resolve(fixture, "compile", "class-path,module-path,module-source-path,module"));
        assertTrue(Files.isRegularFile(descriptor));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void classpathResolutionUsesTheSourceSetRatherThanTheCompilationTaskOverride() throws Exception {
        var fixture = fixture(false);
        jar(fixture.root().resolve("source set.jar"), null);
        jar(fixture.root().resolve("compile task.jar"), null);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                sourceSets.main.compileClasspath = files(rootProject.file('source set.jar'))
                tasks.compileJava.classpath = files(rootProject.file('compile task.jar'))
                """, StandardOpenOption.APPEND);
        String capture = resolve(fixture, "compile", "class-path,source-path");
        assertTrue(capture.contains("source set.jar"), capture);
        assertFalse(capture.contains("compile task.jar"), capture);
    }

    @Test
    void rejectsUnknownProjectPathsAndSourceSetsWithoutReturningArguments() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("prevent-resolution"), "");
        if (supportsConfigurationCache()) {
            Files.writeString(fixture.root().resolve("gradle.properties"),
                    "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\n"
                            + "org.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        for (String[] selection : List.of(
                new String[] {"--project-path", ":missing", "--list-source-sets"},
                new String[] {"--project-path", ":missing", "--source-set", "main", "--classpath", "runtime", "-r", "class-path"},
                new String[] {"--project-path", ":app", "--source-set", "missing", "--classpath", "compile", "-r", "source-path"},
                new String[] {"--project-path", ":app", "--source-set", "missing", "--resolve-compiler-options"})) {
            var arguments = new ArrayList<>(List.of("gradle", "--root-project-dir", fixture.root().toString()));
            arguments.addAll(List.of(selection));
            var output = new StringWriter();
            var error = new StringWriter();
            int code = new Jig().run(new PrintWriter(output, true), new PrintWriter(error, true), arguments.toArray(String[]::new));
            assertEquals(2, code, error.toString());
            assertEquals("", output.toString());
            assertEquals(selection[1].equals(":missing")
                    ? "jig gradle: Unknown project path in this build: :missing\n"
                    : "jig gradle: Unknown source set in project :app: missing\n", error.toString());
        }
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    void sourcePathsIncludeAvailableSourcesForTheSelectedDependencyVersionsAndClasspath() throws Exception {
        var fixture = fixture(false);
        Path repository = Files.createDirectories(fixture.root().resolve("repository"));
        publish(repository, "shared", "1.0", true, "");
        publish(repository, "shared", "2.0", true, "");
        publish(repository, "compile-only", "1.0", true,
                "<dependencies><dependency><groupId>fixture</groupId><artifactId>shared</artifactId><version>2.0</version></dependency></dependencies>");
        publish(repository, "runtime-only", "1.0", true, "");
        publish(repository, "no-sources", "1.0", false, "");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                repositories { maven { url rootProject.file('repository').toURI() } }
                dependencies {
                    implementation 'fixture:shared:1.0'
                    implementation 'fixture:no-sources:1.0'
                    compileOnly 'fixture:compile-only:1.0'
                    runtimeOnly 'fixture:runtime-only:1.0'
                }
                """, StandardOpenOption.APPEND);
        if (supportsConfigurationCache()) {
            Files.writeString(fixture.root().resolve("gradle.properties"),
                    "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\n"
                            + "org.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        }
        for (String classpath : List.of("compile", "runtime")) {
            String sources = resolve(fixture, classpath, "source-path");
            assertTrue(sources.contains(fixture.app().resolve("sources/java").toString()), sources);
            assertTrue(sources.contains(classpath.equals("compile") ? "shared-2.0-sources.jar" : "shared-1.0-sources.jar"), sources);
            assertTrue(sources.contains(classpath + "-only-1.0-sources.jar"), sources);
            assertFalse(sources.contains(classpath.equals("compile") ? "runtime-only" : "compile-only"), sources);
            assertFalse(sources.contains("no-sources-1.0-sources.jar"), sources);
            assertEquals(sources, resolve(fixture, classpath, "source-path"));
        }
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/build")));
    }

    @Test
    @EnabledIf("supportsSourceVariantReselection")
    void sourceViewsSelectPublishedVariantsAndRetainProjectSourceProducers() throws Exception {
        var fixture = fixture(false);
        Path repository = Files.createDirectories(fixture.root().resolve("repository"));
        publish(repository, "variant", "1.0", false, "");
        Path artifact = repository.resolve("fixture/variant/1.0");
        Path pom = artifact.resolve("variant-1.0.pom");
        Files.writeString(pom, Files.readString(pom).replace("<project>", "<project><!-- do_not_remove: published-with-gradle-metadata -->"));
        jar(artifact.resolve("source-bundle.jar"), null);
        Files.writeString(artifact.resolve("variant-1.0.module"), """
                {
                  "formatVersion": "1.1",
                  "component": {"group": "fixture", "module": "variant", "version": "1.0"},
                  "variants": [
                    {
                      "name": "runtimeElements",
                      "attributes": {"org.gradle.category": "library", "org.gradle.usage": "java-runtime", "org.gradle.libraryelements": "jar"},
                      "files": [{"name": "variant-1.0.jar", "url": "variant-1.0.jar"}]
                    },
                    {
                      "name": "sourcesElements",
                      "attributes": {"org.gradle.category": "documentation", "org.gradle.docstype": "sources", "org.gradle.dependency.bundling": "external", "org.gradle.usage": "java-runtime"},
                      "files": [{"name": "source-bundle.jar", "url": "source-bundle.jar"}]
                    }
                  ]
                }
                """);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                repositories { maven { url rootProject.file('repository').toURI() } }
                dependencies { implementation 'fixture:variant:1.0' }
                """, StandardOpenOption.APPEND);
        Files.writeString(fixture.root().resolve("library/build.gradle"), "\njava.withSourcesJar()\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.root().resolve("gradle.properties"),
                "org.gradle.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\n");
        String sources = resolve(fixture, "runtime", "source-path");
        assertTrue(sources.contains("source-bundle.jar"), sources);
        assertTrue(sources.contains(fixture.root().resolve("library/build/libs/library-sources.jar").toString()), sources);
        assertTrue(Files.isRegularFile(fixture.root().resolve("library/build/libs/library-sources.jar")));
        assertFalse(Files.exists(fixture.app().resolve("build")));
        assertFalse(Files.exists(fixture.root().resolve("library/" + classesDirectory())));
        assertEquals(sources, resolve(fixture, "runtime", "source-path"));
    }

    @Test
    void compilerOptionsMatchGradleCompilationWithoutEmittingSourceFilesOrLauncherOptions() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                tasks.compileJava {
                    options.debug = false
                    options.deprecation = true
                    options.warnings = false
                    options.encoding = 'UTF-8'
                    options.compilerArgs += ['-parameters', '-Xlint:deprecation', '-Werror', '-g:lines,vars']
                    options.forkOptions.jvmArgs = ['-Dcompiler.launcher.only=true']
                }
                """, StandardOpenOption.APPEND);
        String captured = compilerOptions(fixture, "main");
        for (String option : List.of("-deprecation", "-nowarn", "-encoding", "-g:none", "-parameters", "-Werror", "-Xlint:deprecation", "-g:lines,vars")) {
            assertTrue(captured.lines().anyMatch(option::equals), captured);
        }
        assertFalse(captured.contains("Main.java"), captured);
        assertFalse(captured.contains("compiler.launcher.only"), captured);
        Path gradleClass = fixture.app().resolve(classesDirectory() + "/app/Main.class");
        assertFalse(Files.exists(gradleClass));
        Path options = temporaryDirectory.resolve("compiler.args");
        run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--source-set", "main",
                "--resolve-compiler-options", "-w", options.toString());
        assertEquals(captured, Files.readString(options));
        Path classes = Files.createDirectories(temporaryDirectory.resolve("manual classes"));
        execute(gradle.javaHome().resolve("bin/javac"), "@" + options, "-d", classes.toString(), fixture.app().resolve("sources/java/app/Main.java").toString());
        execute(Path.of("sh"), fixture.root().resolve("gradlew").toString(), "--project-dir", fixture.root().toString(), "--quiet", ":app:compileJava");
        assertArrayEquals(Files.readAllBytes(classes.resolve("app/Main.class")), Files.readAllBytes(gradleClass));
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void compilerResolutionDelegatesModuleInferenceAndUsesTheCompileTasksModuleVersion() throws Exception {
        var fixture = fixture(true);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                version = 'project-version'
                tasks.compileJava.options.javaModuleVersion = '2.0'
                """, StandardOpenOption.APPEND);
        String captured = compilerOptions(fixture, "main");
        assertTrue(captured.contains("--module-version\n2.0"), captured);
        assertTrue(captured.contains("--module-path\n"), captured);
        assertTrue(captured.contains("plain.jar"), captured);
        assertTrue(captured.contains("shared.jar"), captured);
        Path options = temporaryDirectory.resolve("module.args");
        Files.writeString(options, captured);
        Path classes = temporaryDirectory.resolve("modules");
        execute(gradle.javaHome().resolve("bin/javac"), "@" + options, "-d", classes.toString(),
                fixture.app().resolve("sources/java/module-info.java").toString(), fixture.app().resolve("sources/java/app/Main.java").toString());
        assertTrue(Files.isRegularFile(classes.resolve("module-info.class")));
        Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.compileJava.modularity.inferModulePath = false\n", StandardOpenOption.APPEND);
        assertFalse(compilerOptions(fixture, "main").contains("--module-path\n"));
    }

    @Test
    @EnabledIf("detailedModuleCoverage")
    void compilerResolutionUsesGradlesOwnModuleSourcePathDefaults() throws Exception {
        var fixture = fixture(true);
        Path configured = Files.createDirectories(fixture.app().resolve("configured source path"));
        Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.compileJava.options.sourcepath = files('configured source path')\n",
                StandardOpenOption.APPEND);
        String captured = compilerOptions(fixture, "main");
        // Gradle 6.x replaces an explicit source path for modular compilation;
        // the tested 7.x+ versions retain it. Use the build's own behavior.
        Path expected = atLeast(7, 0) ? configured : fixture.app().resolve("sources/java");
        assertTrue(captured.contains("-sourcepath\n\"" + expected + "\""), captured);
    }

    @Test
    @EnabledIf("detailedCoverage")
    void compilerResolutionRunsExplicitProducerDependenciesBeforeCapturingOptions() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                task generateCompilerArguments {
                    def destination = file('build/compiler-arguments.txt')
                    outputs.file(destination)
                    doLast {
                        destination.parentFile.mkdirs()
                        destination.text = 'generated argument'
                    }
                }
                tasks.compileJava.dependsOn(generateCompilerArguments)
                """ + (atLeast(5, 0) ? """
                class CompilerArgumentsFromFile implements CommandLineArgumentProvider {
                    @InputFile File input
                    Iterable<String> asArguments() { return ['-Akey=' + input.text] }
                }
                tasks.compileJava.options.compilerArgumentProviders.add(new CompilerArgumentsFromFile(input: file('build/compiler-arguments.txt')))
                """ : ""), StandardOpenOption.APPEND);
        // Gradle 4.x itself evaluates compiler providers while discovering task
        // dependencies. Still check explicit producer execution on older versions.
        String captured = compilerOptions(fixture, "main");
        assertEquals("generated argument", Files.readString(fixture.app().resolve("build/compiler-arguments.txt")));
        if (atLeast(5, 0)) {
            assertTrue(captured.contains("\"-Akey=generated argument\""), captured);
        }
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory() + "/app/Main.class")));
    }

    @Test
    @EnabledIf("detailedCoverage")
    void compilerResolutionPreservesOutputsAndHistoryWithoutRunningActionsOrFinalizers() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                if (project.hasProperty('jig.gradle.compiler')) {
                    task compilerFinalizer {
                        doLast { throw new GradleException('compiler finalizer ran') }
                    }
                    tasks.compileJava {
                        enabled = false
                        onlyIf { throw new GradleException('original compiler predicate ran') }
                        doFirst { throw new GradleException('compiler action ran') }
                        doLast { throw new GradleException('compiler action ran') }
                        finalizedBy(compilerFinalizer)
                    }
                }
                """, StandardOpenOption.APPEND);
        execute(Path.of("sh"), fixture.root().resolve("gradlew").toString(), "--project-dir", fixture.root().toString(), "--quiet", ":app:compileJava");
        Path compiled = fixture.app().resolve(classesDirectory() + "/app/Main.class");
        byte[] original = Files.readAllBytes(compiled);
        var modified = Files.getLastModifiedTime(compiled);
        assertTrue(compilerOptions(fixture, "main").contains("-d\n"));
        assertArrayEquals(original, Files.readAllBytes(compiled));
        assertEquals(modified, Files.getLastModifiedTime(compiled));
        String rebuild = execute(Path.of("sh"), fixture.root().resolve("gradlew").toString(), "--project-dir", fixture.root().toString(), "--console", "plain", ":app:compileJava");
        assertTrue(rebuild.contains(":app:compileJava UP-TO-DATE"), rebuild);
    }

    @Test
    @EnabledIf("detailedConfigurationCacheCoverage")
    void compilerResolutionKeepsGeneratorsAndArgumentProvidersLazyAcrossCacheReplay() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.root().resolve("gradle.properties"), "org.gradle.configuration-cache=true\norg.gradle.unsafe.configuration-cache=true\norg.gradle.configuration-cache.problems=fail\norg.gradle.unsafe.configuration-cache-problems=fail\n");
        Files.writeString(fixture.root().resolve("build.gradle"), "\nrootProject.file('evaluations.txt') << 'evaluated\\n'\n", StandardOpenOption.APPEND);
        Files.writeString(fixture.app().resolve("build.gradle"), """
                abstract class GenerateCompilerInput extends DefaultTask {
                    @OutputDirectory abstract org.gradle.api.file.DirectoryProperty getDestination()
                    @TaskAction void generate() {
                        def dir = destination.get().asFile
                        dir.mkdirs()
                        new File(dir, 'Generated.java').text = 'public class Generated {}'
                    }
                }
                abstract class GenerateCompilerArguments extends DefaultTask {
                    @OutputFile abstract org.gradle.api.file.RegularFileProperty getDestination()
                    @TaskAction void generate() {
                        def file = destination.get().asFile
                        file.parentFile.mkdirs()
                        file.text = 'value with spaces'
                    }
                }
                class CompilerArgumentsFromFile implements CommandLineArgumentProvider {
                    @InputFile @PathSensitive(PathSensitivity.NONE)
                    org.gradle.api.provider.Provider<org.gradle.api.file.RegularFile> input
                    @Internal int evaluations
                    Iterable<String> asArguments() {
                        if (++evaluations != 1) { throw new GradleException('compiler provider evaluated more than once') }
                        return ['-Akey=' + input.get().asFile.text]
                    }
                }
                def generator = tasks.register('generateCompilerInput', GenerateCompilerInput) {
                    destination = layout.buildDirectory.dir('compiler-input')
                }
                def arguments = tasks.register('generateCompilerArguments', GenerateCompilerArguments) {
                    destination = layout.buildDirectory.file('compiler-arguments.txt')
                }
                sourceSets.test.java.srcDir(generator.flatMap { it.destination })
                tasks.named('compileTestJava').configure {
                    options.compilerArgumentProviders.add(new CompilerArgumentsFromFile(input: arguments.flatMap { it.destination }))
                }
                """, StandardOpenOption.APPEND);
        Path generated = fixture.app().resolve("build/compiler-input");
        Path arguments = fixture.app().resolve("build/compiler-arguments.txt");
        assertFalse(Files.exists(generated));
        assertFalse(Files.exists(arguments));
        String first = compilerOptions(fixture, "test");
        assertTrue(first.contains("\"-Akey=value with spaces\""), first);
        assertFalse(Files.exists(fixture.app().resolve("build/classes/java/test")));
        Files.delete(generated.resolve("Generated.java"));
        Files.delete(arguments);
        assertEquals(first, compilerOptions(fixture, "test"));
        assertFalse(Files.exists(generated.resolve("Generated.java")));
        assertFalse(Files.exists(arguments));
        assertEquals(first, run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app", "--source-set", "test",
                "--resolve-compiler-options", "--refresh"));
        assertTrue(Files.isRegularFile(generated.resolve("Generated.java")));
        assertTrue(Files.isRegularFile(arguments));
        assertEquals(1, Files.readAllLines(fixture.root().resolve("evaluations.txt")).size());
        Files.writeString(fixture.app().resolve("build.gradle"), "\ntasks.compileTestJava.options.debug = false\n", StandardOpenOption.APPEND);
        assertTrue(compilerOptions(fixture, "test").contains("-g:none\n"));
        assertEquals(2, Files.readAllLines(fixture.root().resolve("evaluations.txt")).size());
    }

    @Test
    @EnabledIf("detailedCoverage")
    void compilerResolutionHandlesEmptyCustomSourceSets() throws Exception {
        var fixture = fixture(false);
        Files.writeString(fixture.app().resolve("build.gradle"), "\nsourceSets { empty {} }\ntasks.compileEmptyJava.options.debug = false\n", StandardOpenOption.APPEND);
        String captured = compilerOptions(fixture, "empty");
        assertTrue(captured.contains("-g:none\n"), captured);
        // Gradle's spec preparation may create its temporary directory, but must
        // not produce compilation outputs, even when there are no source files.
        assertFalse(Files.exists(fixture.app().resolve(classesDirectory())));
    }

    @Test
    @EnabledIf("eagerTaskCoverage")
    void compilerOptionsPreserveProcessingGeneratedSourcesAndNativeHeaders() throws Exception {
        var fixture = fixture(false);
        Path processor = processorJar();
        Path generated = Files.createDirectories(temporaryDirectory.resolve("generated sources"));
        Path headers = Files.createDirectories(temporaryDirectory.resolve("native headers"));
        Files.writeString(fixture.app().resolve("build.gradle"), """
                tasks.compileJava {
                    options.annotationProcessorPath = files('%s')
                    options.compilerArgs += ['-processor', 'processor.Generator', '-Akey=custom value', '-s', '%s', '-h', '%s']
                }
                """.formatted(processor, generated, headers), StandardOpenOption.APPEND);
        Path main = fixture.app().resolve("sources/java/app/Main.java");
        Files.writeString(main, "package app; public class Main { public static String value = generated.Generated.VALUE; public native int number(); }\n");
        String captured = compilerOptions(fixture, "main");
        assertTrue(captured.contains("-processor\nprocessor.Generator"), captured);
        assertTrue(captured.contains("\"-Akey=custom value\""), captured);
        assertFalse(captured.contains("-proc:none\n"), captured);
        assertFalse(Files.exists(generated.resolve("generated/Generated.java")));
        Path options = temporaryDirectory.resolve("processing.args");
        Files.writeString(options, captured);
        Path classes = Files.createDirectories(temporaryDirectory.resolve("processing classes"));
        execute(gradle.javaHome().resolve("bin/javac"), "@" + options, "-d", classes.toString(), main.toString());
        String generatedSource = Files.readString(generated.resolve("generated/Generated.java"));
        String generatedHeader = Files.readString(headers.resolve("app_Main.h"));
        execute(Path.of("sh"), fixture.root().resolve("gradlew").toString(), "--project-dir", fixture.root().toString(), "--quiet", ":app:compileJava");
        assertEquals(generatedSource, Files.readString(generated.resolve("generated/Generated.java")));
        assertEquals(generatedHeader, Files.readString(headers.resolve("app_Main.h")));
        for (String name : List.of("app/Main.class", "generated/Generated.class")) {
            assertArrayEquals(Files.readAllBytes(classes.resolve(name)),
                    Files.readAllBytes(fixture.app().resolve(classesDirectory()).resolve(name)), name);
        }
    }

    @Test
    @EnabledIf("detailedConfigurationCacheCoverage")
    void compilerResolutionUsesTaskOverridesWithoutRealizingUnusedSourceSetProducers() throws Exception {
        var fixture = fixture(false);
        Path alternative = Files.createDirectories(fixture.app().resolve("alternative"));
        Files.writeString(alternative.resolve("Alternative.java"), "public class Alternative {}\n");
        Files.writeString(fixture.app().resolve("build.gradle"), """
                abstract class UnusedSourceProducer extends DefaultTask {
                    @OutputDirectory abstract org.gradle.api.file.DirectoryProperty getDestination()
                }
                def unused = tasks.register('unusedSourceProducer', UnusedSourceProducer) {
                    throw new GradleException('unused source-set producer was realized')
                }
                sourceSets.main.java.srcDir(unused.flatMap { it.destination })
                tasks.compileJava {
                    setSource(fileTree('alternative'))
                    classpath = files(rootProject.file('plain.jar'))
                }
                """, StandardOpenOption.APPEND);
        String captured = compilerOptions(fixture, "main");
        assertTrue(captured.contains("plain.jar"), captured);
        assertFalse(captured.contains("shared.jar"), captured);
        assertFalse(captured.contains("Alternative.java"), captured);
    }

    private Path moduleClasses(String name) throws Exception {
        Path source = Files.createDirectories(temporaryDirectory.resolve(name)).resolve("module-info.java");
        Files.writeString(source, "module " + name + " {}\n");
        Path classes = source.getParent().resolve("classes");
        execute(gradle.javaHome().resolve("bin/javac"), "-d", classes.toString(), source.toString());
        return classes;
    }

    private static void moduleJar(Path path, byte[] descriptor, boolean versioned, boolean multiRelease) throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Name.MANIFEST_VERSION, "1.0");
        if (multiRelease) {
            manifest.getMainAttributes().put(Name.MULTI_RELEASE, "true");
        }
        try (var output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            output.putNextEntry(new JarEntry(versioned ? "META-INF/versions/9/module-info.class" : "module-info.class"));
            output.write(descriptor);
            output.closeEntry();
        }
    }

    private Path processorJar() throws Exception {
        Path sources = Files.createDirectories(temporaryDirectory.resolve("processor source"));
        Path source = sources.resolve("Generator.java");
        Files.writeString(source, """
                package processor;
                import java.io.IOException;
                import java.util.Set;
                import javax.annotation.processing.*;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.TypeElement;
                @SupportedAnnotationTypes("*")
                @SupportedOptions("key")
                public class Generator extends AbstractProcessor {
                    private boolean generated;
                    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                    @Override public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
                        if (!generated && !round.processingOver()) {
                            generated = true;
                            try (java.io.Writer writer = processingEnv.getFiler().createSourceFile("generated.Generated").openWriter()) {
                                writer.write("package generated; public class Generated { public static final String VALUE = \\\""
                                    + processingEnv.getOptions().get("key") + "\\\"; }");
                            } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
                        }
                        return false;
                    }
                }
                """);
        Path classes = Files.createDirectories(temporaryDirectory.resolve("processor classes"));
        execute(gradle.javaHome().resolve("bin/javac"), "-d", classes.toString(), source.toString());
        Path jar = temporaryDirectory.resolve("processor.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar)); var paths = Files.walk(classes)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                output.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, output);
                output.closeEntry();
            }
        }
        return jar;
    }

    private static String compilerOptions(Fixture fixture, String sourceSet) {
        return run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", sourceSet, "--resolve-compiler-options");
    }

    private static String projectTsv(Map<String, Path> projects, Map<String, List<String>> sourceSets) {
        var rows = new ArrayList<String>();
        projects.forEach((selector, directory) -> {
            var names = sourceSets.getOrDefault(selector, List.of());
            if (names.isEmpty()) {
                rows.add(directory + "\t" + selector + "\t\t");
            } else {
                for (String name : names) {
                    for (String classpath : List.of("compile", "runtime")) {
                        rows.add(directory + "\t" + selector + "\t" + name + "\t" + classpath);
                    }
                }
            }
        });
        return String.join("\n", rows.stream().sorted().toList()) + "\n";
    }

    private Fixture fixture(boolean modular) throws Exception {
        Path root = Files.createDirectories(temporaryDirectory.resolve("build with spaces")).toRealPath();
        Path app = Files.createDirectories(root.resolve("layout/application"));
        Path lib = Files.createDirectories(root.resolve("library"));
        Files.createDirectories(root.resolve("plain"));
        Files.writeString(root.resolve("gradlew"), "#!/bin/sh\nexport JAVA_HOME="
                + shellQuote(gradle.javaHome().toString())
                + "\nexec sh "
                + shellQuote(gradle.executable().toString())
                + " \"$@\"\n");
        Files.writeString(root.resolve("settings.gradle"),
                """
                rootProject.name = 'fixture'
                include 'app', 'library', 'plain'
                project(':app').projectDir = file('layout/application')
                """ + "// fixture " + java.util.UUID.randomUUID() + "\n");
        Files.writeString(root.resolve("build.gradle"),
                """
                allprojects {
                    configurations.all {
                        incoming.beforeResolve {
                            if (rootProject.file('prevent-resolution').exists()) {
                                throw new GradleException('Unexpected dependency resolution')
                            }
                        }
                    }
                }
                """);
        Files.writeString(lib.resolve("build.gradle"), "plugins { id 'java-library' }\n");
        Path librarySources = Files.createDirectories(lib.resolve("src/main/java/lib"));
        Files.writeString(librarySources.resolve("Library.java"), "package lib; public class Library { public static String hello() { return \"hello\"; } }\n");
        Files.writeString(app.resolve("build.gradle"),
                """
                plugins { id 'application' }
                sourceSets.main.java.srcDirs = ['sources/java']
                dependencies {
                    implementation project(':library')
                    implementation files(rootProject.file('shared.jar'))
                    implementation files(rootProject.file('plain.jar'))
                    compileOnly files(rootProject.file('compile only.jar'))
                    runtimeOnly files(rootProject.file('runtime only.jar'))
                }
                """
                        + (atLeast(6, 4) ? "application { mainClass = 'app.Main' }\n" : "mainClassName = 'app.Main'\n")
                        + (supportsRelease() ? "tasks.withType(JavaCompile).configureEach { options.release = " + javaRelease() + " }\n"
                                : "sourceCompatibility = targetCompatibility = '" + javaRelease() + "'\n")
                        + (modular ? "java.modularity.inferModulePath = true\napplication { mainModule = 'app.mod' }\n" : ""));
        Path sources = Files.createDirectories(app.resolve("sources/java/app"));
        Files.writeString(sources.resolve("Main.java"), "package app; public class Main { public static void main(String[] args) { System.out.println(lib.Library.hello()); } }\n");
        if (modular) {
            Files.writeString(librarySources.getParent()
                    .resolve("module-info.java"),
                    "module lib.mod { exports lib; }\n");
            Files.writeString(sources.getParent()
                    .resolve("module-info.java"),
                    "module app.mod { requires lib.mod; }\n");
        }
        jar(root.resolve("shared.jar"), "shared.mod");
        jar(root.resolve("compile only.jar"), "compile.only");
        jar(root.resolve("runtime only.jar"), "runtime.only");
        jar(root.resolve("plain.jar"), null);
        return new Fixture(root, app);
    }

    private static List<GradleDistribution> gradleVersions() {
        return List.of(new GradleDistribution("3.5.1", 8), new GradleDistribution("4.0", 8), new GradleDistribution("4.10.3", 8),
                new GradleDistribution("5.6.4", 11), new GradleDistribution("6.6.1", 11),
                new GradleDistribution("6.9.4", 11), new GradleDistribution("7.6.6", 17),
                new GradleDistribution("8.5", 17), new GradleDistribution("9.6.1", 17),
                new GradleDistribution("9.7.1", 17));
    }

    private static boolean availableJdks() {
        return List.of(8, 11, 17).stream().allMatch(version -> System.getenv("JIG_TEST_GRADLE_JAVA_" + version + "_HOME") != null);
    }

    private boolean atLeast(int major, int minor) {
        return gradle.atLeast(major, minor);
    }

    private String classesDirectory() {
        return atLeast(4, 0) ? "build/classes/java/main" : "build/classes/main";
    }

    private int javaRelease() {
        return gradle.javaVersion();
    }

    private boolean detailedCoverage() {
        return gradle.version().equals("9.7.1");
    }

    private boolean eagerTaskCoverage() {
        // Old eager task containers and current Gradle.
        return gradle.version().equals("3.5.1") || detailedCoverage();
    }

    private boolean detailedModuleCoverage() {
        // First tested module inference API and current Gradle.
        return (gradle.version().equals("6.6.1") || detailedCoverage()) && supportsModules();
    }

    private boolean detailedReleaseCoverage() {
        return (gradle.version().equals("6.6.1") || detailedCoverage()) && supportsRelease();
    }

    private boolean detailedArgumentProviderCoverage() {
        return (gradle.version().equals("4.10.3") || detailedCoverage()) && supportsArgumentProviders();
    }

    private boolean detailedLazyTaskCoverage() {
        return (gradle.version().equals("4.10.3") || detailedCoverage()) && supportsLazyTasks();
    }

    private boolean detailedConfigurationCacheCoverage() {
        // Initial configuration-cache protocol and current Gradle. Composite
        // identity/cache behavior remains covered on every supporting version.
        return (gradle.version().equals("6.6.1") || detailedCoverage()) && supportsConfigurationCache();
    }

    private boolean supportsRelease() {
        return atLeast(6, 6);
    }

    private boolean supportsSourceVariantReselection() {
        return atLeast(7, 5);
    }

    private boolean supportsModules() {
        return atLeast(6, 6) && javaRelease() >= 9;
    }

    private boolean supportsArgumentProviders() {
        return atLeast(4, 6);
    }

    private boolean supportsLazyTasks() {
        return atLeast(4, 9);
    }

    private boolean supportsConfigurationCache() {
        return atLeast(6, 6);
    }

    private boolean supportsCompositeCapture() {
        // Gradle 3.5 does not apply invocation init scripts to included builds.
        return atLeast(4, 0);
    }

    private boolean supportsNamedCompositeCapture() {
        return atLeast(6, 0);
    }

    private static Path trackGradleInvocations(Fixture fixture) throws Exception {
        Path wrapper = fixture.root().resolve("gradlew");
        Path launches = fixture.root().resolve("launches.txt");
        Files.writeString(wrapper, Files.readString(wrapper).replace("#!/bin/sh\n",
                "#!/bin/sh\nprintf 'launch\\n' >> " + shellQuote(launches.toString()) + "\n"));
        return launches;
    }

    private static void publish(Path repository, String artifact, String version, boolean sources, String dependencies) throws Exception {
        Path directory = Files.createDirectories(repository.resolve("fixture/" + artifact + "/" + version));
        String name = artifact + "-" + version;
        Files.writeString(directory.resolve(name + ".pom"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId><artifactId>" + artifact
                        + "</artifactId><version>" + version + "</version>" + dependencies + "</project>\n");
        jar(directory.resolve(name + ".jar"), null);
        if (sources) {
            jar(directory.resolve(name + "-sources.jar"), null);
        }
    }

    private static void jar(Path path, String module) throws Exception {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Name.MANIFEST_VERSION, "1.0");
        if (module != null) {
            manifest.getMainAttributes().putValue("Automatic-Module-Name", module);
        }
        try (var output = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            output.finish();
        }
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private static String execute(String tool, String... arguments) throws Exception {
        return execute(Path.of(System.getProperty("java.home"), "bin", tool), arguments);
    }

    private static String execute(Path tool, String... arguments) throws Exception {
        var command = new ArrayList<String>();
        command.add(tool.toString());
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream()
                .readAllBytes(),
                        StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }

    private static String resolve(Fixture fixture, String classpath, String options) {
        return resolve(fixture, "main", classpath, options);
    }

    private static String resolve(Fixture fixture, String sourceSet, String classpath, String options) {
        return run("gradle", "--root-project-dir", fixture.root().toString(), "--project-path", ":app",
                "--source-set", sourceSet, "--classpath", classpath, "-r", options);
    }

    private static String run(String... arguments) {
        var output = new StringWriter();
        var error = new StringWriter();
        int code = new Jig().run(new PrintWriter(output, true), new PrintWriter(error, true), arguments);
        assertEquals(0, code, error.toString());
        return output.toString();
    }

    private record Fixture(Path root, Path app) {}
}
