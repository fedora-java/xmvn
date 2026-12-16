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
package org.fedoraproject.xmvn.mojo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.fedoraproject.xmvn.metadata.ArtifactMetadata;
import org.fedoraproject.xmvn.metadata.Dependency;
import org.junit.jupiter.api.Test;

/**
 * Test that bundled dependencies are dropped from the installation plan and that dependencies only
 * reachable through bundled ones are added.
 */
class BundledArtifactsTest {

    private static Dependency dependency(String groupId, String artifactId, String version) {
        Dependency dependency = new Dependency();
        dependency.setGroupId(groupId);
        dependency.setArtifactId(artifactId);
        dependency.setExtension("jar");
        dependency.setClassifier("");
        dependency.setRequestedVersion(version);
        return dependency;
    }

    private static ArtifactMetadata artifact(String extension) {
        ArtifactMetadata artifact = new ArtifactMetadata();
        artifact.setGroupId("org.example");
        artifact.setArtifactId("app");
        artifact.setExtension(extension);
        artifact.setVersion("1.0");
        artifact.addDependency(dependency("com.ongres.scram", "scram-client", "3.2"));
        artifact.addDependency(dependency("org.kept", "kept", "2"));
        return artifact;
    }

    private static List<String> dependencies(ArtifactMetadata artifact) {
        return artifact.getDependencies().stream()
                .map(d -> d.getGroupId() + ":" + d.getArtifactId() + ":" + d.getRequestedVersion())
                .toList();
    }

    @Test
    void parseArtifactList() {
        List<Dependency> dependencies =
                InstallMojo.parseArtifactList(
                        "g:a:jar:1;g:b:jar:tests:2;g:c:jar::;g:d:pom:cla:;invalid");
        assertThat(dependencies).hasSize(4);
        assertThat(dependencies.get(0).getRequestedVersion()).isEqualTo("1");
        assertThat(dependencies.get(1).getClassifier()).isEqualTo("tests");
        assertThat(dependencies.get(1).getRequestedVersion()).isEqualTo("2");
        assertThat(dependencies.get(2).getRequestedVersion()).isEqualTo("SYSTEM");
        assertThat(dependencies.get(3).getExtension()).isEqualTo("pom");
        assertThat(dependencies.get(3).getClassifier()).isEqualTo("cla");
        assertThat(InstallMojo.parseArtifactList(null)).isEmpty();
    }

    @Test
    void noBundledArtifacts() {
        ArtifactMetadata artifact = artifact("jar");
        InstallMojo.applyBundledArtifacts(artifact, null, null);
        assertThat(artifact.getProperties()).doesNotContainKey("bundledArtifacts");
        assertThat(dependencies(artifact))
                .containsExactly("com.ongres.scram:scram-client:3.2", "org.kept:kept:2");
    }

    @Test
    void bundledDependenciesAreReplaced() {
        String bundled =
                "com.ongres.scram:scram-client:jar:3.4;com.ongres.scram:scram-common:jar::";
        String promoted = "org.promoted:promoted:jar:1;org.kept:kept:jar:2";

        ArtifactMetadata jar = artifact("jar");
        InstallMojo.applyBundledArtifacts(jar, bundled, promoted);
        assertThat(jar.getProperties().getProperty("bundledArtifacts")).isEqualTo(bundled);
        assertThat(dependencies(jar)).containsExactly("org.kept:kept:2", "org.promoted:promoted:1");

        ArtifactMetadata pom = artifact("pom");
        InstallMojo.applyBundledArtifacts(pom, bundled, promoted);
        assertThat(pom.getProperties()).doesNotContainKey("bundledArtifacts");
        assertThat(dependencies(pom)).containsExactly("org.kept:kept:2", "org.promoted:promoted:1");
    }
}
