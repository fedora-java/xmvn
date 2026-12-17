/*-
 * Copyright (c) 2026 Red Hat, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.fedoraproject.xmvn.connector.maven;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests recording of artifacts bundled by maven-shade-plugin. */
class XMvnShadeListenerTest {
    /** Mirrors the fields of maven-shade-plugin ArtifactSet. */
    public static class FakeArtifactSet {
        private final Set<String> includes = new LinkedHashSet<>();
        private final Set<String> excludes = new LinkedHashSet<>();

        public Set<String> getIncludes() {
            return includes;
        }

        public Set<String> getExcludes() {
            return excludes;
        }
    }

    /** Mirrors the fields of maven-shade-plugin ShadeMojo read by the listener. */
    public static class FakeShadeMojo {
        FakeArtifactSet artifactSet;
        String shadedGroupFilter;
        boolean shadedArtifactAttached;
        String shadedClassifierName = "shaded";
        File outputFile;
        boolean skip;
        List<String> extraArtifacts;
    }

    @TempDir private Path tempDir;

    private Path stateDir;
    private XMvnShadeListener listener;
    private MavenProject project;
    private Artifact fooExtra;

    @BeforeEach
    void setUp() throws Exception {
        stateDir = tempDir.resolve("xmvn");
        listener = new XMvnShadeListener();
        listener.setXmvnStateDir(stateDir);

        project = new MavenProject();
        project.setGroupId("org.example");
        project.setArtifactId("app");
        project.setVersion("1.0");

        // app -> foo -> bar -> qux
        // app -> foo-extra
        // app -> bar-bom (pom)
        Artifact foo = artifact("com.foo", "foo", "1.2", "jar");
        foo.setFile(jarWithVersion("com.foo", "foo", "1.3"));
        fooExtra = artifact("com.foo", "foo-extra", "1.2", "jar");
        Artifact bar = artifact("org.bar", "bar", "2.0-SNAPSHOT", "jar");
        Artifact qux = artifact("net.qux", "qux", "4", "jar");
        Artifact barBom = artifact("org.bar", "bar-bom", "2.0", "pom");

        String app = "org.example:app:jar:1.0";
        foo.setDependencyTrail(List.of(app, foo.getId()));
        fooExtra.setDependencyTrail(List.of(app, fooExtra.getId()));
        bar.setDependencyTrail(List.of(app, foo.getId(), bar.getId()));
        qux.setDependencyTrail(List.of(app, foo.getId(), bar.getId(), qux.getId()));
        barBom.setDependencyTrail(List.of(app, barBom.getId()));

        project.setArtifacts(new LinkedHashSet<>(List.of(foo, fooExtra, bar, qux, barBom)));
    }

    private static Artifact artifact(
            String groupId, String artifactId, String version, String type) {
        return new DefaultArtifact(
                groupId,
                artifactId,
                version,
                "compile",
                type,
                null,
                new DefaultArtifactHandler(type));
    }

    private File jarWithVersion(String groupId, String artifactId, String version)
            throws Exception {
        Path jar = tempDir.resolve(artifactId + ".jar");
        try (OutputStream file = Files.newOutputStream(jar);
                JarOutputStream stream = new JarOutputStream(file)) {
            stream.putNextEntry(
                    new JarEntry(
                            "META-INF/maven/" + groupId + "/" + artifactId + "/pom.properties"));
            Properties properties = new Properties();
            properties.setProperty("groupId", groupId);
            properties.setProperty("artifactId", artifactId);
            properties.setProperty("version", version);
            properties.store(stream, null);
            stream.closeEntry();
        }
        return jar.toFile();
    }

    private List<String> property(String key) throws Exception {
        Path file = stateDir.resolve("properties");
        if (!Files.exists(file)) {
            return null;
        }
        Properties properties = new Properties();
        try (InputStream stream = Files.newInputStream(file)) {
            properties.load(stream);
        }
        String value = properties.getProperty("org.example/app/1.0/" + key);
        return value == null ? null : Arrays.asList(value.split(";"));
    }

    @Test
    void allDependenciesBundled() throws Exception {
        listener.shaded(new FakeShadeMojo(), project, Set.of());

        // Version from pom.properties, others unknown
        assertThat(property("bundledArtifacts"))
                .containsExactly(
                        "com.foo:foo:jar:1.3",
                        "com.foo:foo-extra:jar::",
                        "org.bar:bar:jar::",
                        "net.qux:qux:jar::");
        // bar-bom is a direct dependency, nothing to promote
        assertThat(property("promotedArtifacts")).isNull();
    }

    @Test
    void reactorVersion() throws Exception {
        FakeShadeMojo mojo = new FakeShadeMojo();
        mojo.artifactSet = new FakeArtifactSet();
        mojo.artifactSet.includes.add("com.foo:foo-extra");

        listener.shaded(mojo, project, Set.of("com.foo:foo-extra:1.2"));

        assertThat(property("bundledArtifacts")).containsExactly("com.foo:foo-extra:jar:1.2");
    }

    @Test
    void includesAndExcludes() throws Exception {
        FakeShadeMojo mojo = new FakeShadeMojo();
        mojo.artifactSet = new FakeArtifactSet();
        mojo.artifactSet.includes.add("com.foo:*");
        mojo.artifactSet.excludes.add("com.foo:*-extra");
        mojo.extraArtifacts = List.of("net.baz:baz:3");

        listener.shaded(mojo, project, Set.of());

        assertThat(property("bundledArtifacts"))
                .containsExactly("com.foo:foo:jar:1.3", "net.baz:baz:jar:3");
        // bar was only reachable through foo; qux is still reachable through bar
        assertThat(property("promotedArtifacts")).containsExactly("org.bar:bar:jar:2.0-SNAPSHOT");
    }

    @Test
    void groupFilter() throws Exception {
        FakeShadeMojo mojo = new FakeShadeMojo();
        mojo.shadedGroupFilter = "org.";

        listener.shaded(mojo, project, Set.of());

        assertThat(property("bundledArtifacts")).containsExactly("org.bar:bar:jar::");
        // bar is reached through foo, which is not bundled
        assertThat(property("promotedArtifacts")).isNull();
    }

    @Test
    void attachedArtifactUsesClassifierKey() throws Exception {
        FakeShadeMojo mojo = new FakeShadeMojo();
        mojo.shadedArtifactAttached = true;
        mojo.shadedClassifierName = "all";
        mojo.artifactSet = new FakeArtifactSet();
        mojo.artifactSet.includes.add("com.foo:foo");

        listener.shaded(mojo, project, Set.of());

        assertThat(property("bundledArtifacts")).isNull();
        assertThat(property("promotedArtifacts")).isNull();
        assertThat(property("bundledArtifacts.all")).containsExactly("com.foo:foo:jar:1.3");
        assertThat(property("promotedArtifacts.all"))
                .containsExactly("org.bar:bar:jar:2.0-SNAPSHOT");
    }

    @Test
    void multipleExecutionsAreMerged() throws Exception {
        FakeShadeMojo first = new FakeShadeMojo();
        first.artifactSet = new FakeArtifactSet();
        first.artifactSet.includes.add("com.foo:foo");
        FakeShadeMojo second = new FakeShadeMojo();
        second.artifactSet = new FakeArtifactSet();
        second.artifactSet.includes.add("net.qux:*");

        listener.shaded(first, project, Set.of());
        listener.shaded(second, project, Set.of());

        assertThat(property("bundledArtifacts"))
                .containsExactly("com.foo:foo:jar:1.3", "net.qux:qux:jar::");
    }

    @Test
    void skippedOrSeparateOutputRecordsNothing() throws Exception {
        FakeShadeMojo skipped = new FakeShadeMojo();
        skipped.skip = true;
        listener.shaded(skipped, project, Set.of());

        FakeShadeMojo separate = new FakeShadeMojo();
        separate.outputFile = new File("/tmp/shaded.jar");
        listener.shaded(separate, project, Set.of());

        assertThat(property("bundledArtifacts")).isNull();
    }
}
