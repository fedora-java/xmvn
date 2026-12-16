/*-
 * Copyright (c) 2012-2026 Red Hat, Inc.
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

import io.kojan.xml.XMLException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import javax.inject.Inject;
import org.apache.maven.api.DependencyCoordinates;
import org.apache.maven.api.ProducedArtifact;
import org.apache.maven.api.Project;
import org.apache.maven.api.Session;
import org.apache.maven.api.model.Exclusion;
import org.apache.maven.api.services.ArtifactManager;
import org.apache.maven.api.services.DependencyCoordinatesFactory;
import org.apache.maven.api.services.ProjectManager;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.fedoraproject.xmvn.logging.Logger;
import org.fedoraproject.xmvn.metadata.ArtifactMetadata;
import org.fedoraproject.xmvn.metadata.Dependency;
import org.fedoraproject.xmvn.metadata.DependencyExclusion;
import org.fedoraproject.xmvn.metadata.PackageMetadata;

/**
 * @author Mikolaj Izdebski
 */
@Mojo(name = "install", aggregator = true, requiresDependencyResolution = ResolutionScope.NONE)
public class InstallMojo extends AbstractMojo {

    private final Logger logger;
    private final Session session;
    private final ProjectManager projectManager;
    private final ArtifactManager artifactManager;
    private final DependencyCoordinatesFactory dependencyCoordsFactory;

    @Inject
    public InstallMojo(
            Logger logger,
            Session session,
            ProjectManager projectManager,
            ArtifactManager artifactManager,
            DependencyCoordinatesFactory dependencyCoordinatesFactory) {
        this.logger = logger;
        this.session = session;
        this.projectManager = projectManager;
        this.artifactManager = artifactManager;
        this.dependencyCoordsFactory = dependencyCoordinatesFactory;
    }

    private PackageMetadata readInstallationPlan(Path planPath) throws MojoExecutionException {
        if (!Files.exists(planPath)) {
            return new PackageMetadata();
        }

        try {
            return PackageMetadata.readFromXML(planPath);
        } catch (XMLException | IOException e) {
            throw new MojoExecutionException(
                    "Failed to read reactor installation plan " + planPath, e);
        }
    }

    private void writeInstallationPlan(PackageMetadata plan, Path planPath)
            throws MojoExecutionException {
        try {
            plan.writeToXML(planPath);
        } catch (XMLException | IOException e) {
            throw new MojoExecutionException(
                    "Unable to write reactor installation plan " + planPath, e);
        }
    }

    /**
     * Dump project dependencies with "system" scope and fail if there are any such dependencies are
     * found.
     */
    private void handleSystemDependencies() throws MojoFailureException {
        boolean systemDepsFound = false;

        for (Project project : session.getProjects()) {
            for (org.apache.maven.api.model.Dependency dependency :
                    project.getModel().getDependencies()) {
                if ("system".equals(dependency.getScope())) {
                    logger.error(
                            "Reactor project {}:{} has system-scoped dependency: {}:{}",
                            project.getGroupId(),
                            project.getArtifactId(),
                            dependency.getGroupId(),
                            dependency.getArtifactId());
                    systemDepsFound = true;
                }
            }
        }

        if (systemDepsFound) {
            throw new MojoFailureException(
                    "Some reactor artifacts have dependencies with scope \"system\"."
                            + " Such dependencies are not supported by XMvn installer."
                            + " You should either remove any dependencies with scope \"system\""
                            + " before the build or not run XMvn instaler.");
        }
    }

    private static Properties readProjectProperties(Path propertiesPath)
            throws MojoExecutionException {
        Properties properties = new Properties();
        if (Files.exists(propertiesPath)) {
            try (InputStream stream = Files.newInputStream(propertiesPath)) {
                properties.load(stream);
            } catch (IOException e) {
                throw new MojoExecutionException(
                        "Unable to read XMvn project properties " + propertiesPath, e);
            }
        }
        return properties;
    }

    private static String dependencyKey(
            String groupId, String artifactId, String extension, String classifier) {
        return groupId + ":" + artifactId + ":" + extension + ":" + classifier;
    }

    /**
     * Parses a list of {@code groupId:artifactId:extension[:classifier]:version} coordinates
     * separated by {@code ;}, where the version may be empty.
     */
    static List<Dependency> parseArtifactList(String value) {
        List<Dependency> dependencies = new ArrayList<>();
        if (value == null) {
            return dependencies;
        }
        for (String item : value.split(";")) {
            String[] tokens = item.split(":", -1);
            if (tokens.length != 4 && tokens.length != 5) {
                continue;
            }
            Dependency dependency = new Dependency();
            dependency.setGroupId(tokens[0]);
            dependency.setArtifactId(tokens[1]);
            dependency.setExtension(tokens[2]);
            dependency.setClassifier(tokens.length == 5 ? tokens[3] : "");
            String version = tokens[tokens.length - 1];
            dependency.setRequestedVersion(
                    version.isEmpty()
                            ? org.fedoraproject.xmvn.artifact.Artifact.DEFAULT_VERSION
                            : version);
            dependencies.add(dependency);
        }
        return dependencies;
    }

    /**
     * Records artifacts bundled into the artifact, drops dependencies on them and adds dependencies
     * that were only reachable through them.
     *
     * @param artifact artifact metadata with dependencies from the model
     * @param bundled value of {@code bundledArtifacts} project property, may be {@code null}
     * @param promoted value of {@code promotedArtifacts} project property, may be {@code null}
     */
    static void applyBundledArtifacts(ArtifactMetadata artifact, String bundled, String promoted) {
        if (bundled == null) {
            return;
        }
        if (!"pom".equals(artifact.getExtension())) {
            artifact.getProperties().setProperty("bundledArtifacts", bundled);
        }

        Set<String> bundledKeys = new LinkedHashSet<>();
        for (Dependency dependency : parseArtifactList(bundled)) {
            bundledKeys.add(
                    dependencyKey(
                            dependency.getGroupId(),
                            dependency.getArtifactId(),
                            dependency.getExtension(),
                            dependency.getClassifier()));
        }

        // Bundled dependencies are not needed at runtime
        Set<String> dependencyKeys = new LinkedHashSet<>();
        for (Dependency dependency : new ArrayList<>(artifact.getDependencies())) {
            String key =
                    dependencyKey(
                            dependency.getGroupId(),
                            dependency.getArtifactId(),
                            dependency.getExtension(),
                            dependency.getClassifier());
            if (bundledKeys.contains(key)) {
                artifact.removeDependency(dependency);
            } else {
                dependencyKeys.add(key);
            }
        }

        // Dependencies of bundled artifacts that are not bundled themselves
        for (Dependency dependency : parseArtifactList(promoted)) {
            String key =
                    dependencyKey(
                            dependency.getGroupId(),
                            dependency.getArtifactId(),
                            dependency.getExtension(),
                            dependency.getClassifier());
            if (dependencyKeys.add(key)) {
                artifact.addDependency(dependency);
            }
        }
    }

    private void addArtifactToPlan(
            PackageMetadata plan,
            ProducedArtifact mavenArtifact,
            Path artifactPath,
            String type,
            Project project,
            Properties projectProperties)
            throws MojoExecutionException {

        ArtifactMetadata artifact = new ArtifactMetadata();
        artifact.setGroupId(mavenArtifact.getGroupId());
        artifact.setArtifactId(mavenArtifact.getArtifactId());
        artifact.setExtension(mavenArtifact.getExtension());
        artifact.setClassifier(mavenArtifact.getClassifier());
        artifact.setVersion(mavenArtifact.getVersion().toString());
        artifact.setPath(artifactPath.toString());
        artifact.getProperties().put("type", type);

        for (var mavenDependency : project.getModel().getDependencies()) {
            DependencyCoordinates coords = dependencyCoordsFactory.create(session, mavenDependency);
            String scope = mavenDependency.getScope();
            logger.debug("Processing dependency {} with scope {}", coords, scope);
            if (scope == null
                    || scope.isEmpty()
                    || scope.equals("compile")
                    || scope.equals("runtime")) {
                logger.debug("Dependency is included");
                Dependency dependency = new Dependency();
                dependency.setGroupId(coords.getGroupId());
                dependency.setArtifactId(coords.getArtifactId());
                dependency.setExtension(coords.getExtension());
                dependency.setClassifier(coords.getClassifier());
                dependency.setRequestedVersion(coords.getVersionConstraint().toString());
                dependency.setOptional(mavenDependency.isOptional());

                for (Exclusion mavenExclusion : mavenDependency.getExclusions()) {
                    DependencyExclusion exclusion = new DependencyExclusion();
                    exclusion.setGroupId(mavenExclusion.getGroupId());
                    exclusion.setArtifactId(mavenExclusion.getArtifactId());
                    dependency.addExclusion(exclusion);
                }

                artifact.addDependency(dependency);
            } else {
                logger.debug("Dependency is not included, scope {} is not transitive", scope);
            }
        }

        // An attached shaded artifact has its own key, the main artifact and
        // its POM share the key of the main artifact
        String keyPrefix =
                project.getGroupId()
                        + "/"
                        + project.getArtifactId()
                        + "/"
                        + project.getVersion()
                        + "/";
        String classifier = artifact.getClassifier();
        String suffix = classifier == null || classifier.isEmpty() ? "" : "." + classifier;
        applyBundledArtifacts(
                artifact,
                projectProperties.getProperty(keyPrefix + "bundledArtifacts" + suffix),
                projectProperties.getProperty(keyPrefix + "promotedArtifacts" + suffix));

        plan.addArtifact(artifact);
    }

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        handleSystemDependencies();

        Path planPath = Path.of(".xmvn-reactor");
        PackageMetadata plan = readInstallationPlan(planPath);

        Path storageDir = Path.of(".xmvn").resolve("install-repo");
        InstallationPlanStorage storage = new InstallationPlanStorage(storageDir);

        Properties projectProperties =
                readProjectProperties(Path.of(".xmvn").resolve("properties"));

        for (Project project : session.getProjects()) {

            String type = project.getPackaging().type().id();

            for (ProducedArtifact artifact : projectManager.getAllArtifacts(project)) {
                logger.debug("Trying to install artifact {}", artifact);
                Optional<Path> optionalPath = artifactManager.getPath(artifact);
                if (optionalPath.isEmpty()) {
                    logger.warn(
                            "Skipped installation of artifact {}: artifact was not produced yet",
                            artifact);
                    continue;
                }
                Path path = optionalPath.get();
                logger.debug("Artifact file was resolved to {}", path);
                if (!Files.isRegularFile(path)) {
                    logger.warn(
                            "Skipped installation of artifact {}: artifact file {} is not a regular file",
                            artifact,
                            path);
                    continue;
                }

                Path persistentPath = storage.persistArtifact(path);

                addArtifactToPlan(plan, artifact, persistentPath, type, project, projectProperties);
            }
        }

        writeInstallationPlan(plan, planPath);
    }
}
