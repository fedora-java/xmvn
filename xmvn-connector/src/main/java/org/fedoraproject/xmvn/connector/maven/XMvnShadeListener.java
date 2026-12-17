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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.MojoExecutionEvent;
import org.apache.maven.execution.MojoExecutionListener;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;

/**
 * Records artifacts bundled by maven-shade-plugin, so that XMvn installer can add them to artifact
 * metadata as {@code bundledArtifacts} property and drop the bundled dependencies.
 *
 * <p>The listener writes project properties {@code bundledArtifacts[.classifier]} and {@code
 * promotedArtifacts[.classifier]} to {@code .xmvn/properties}. Each value is a list of {@code
 * groupId:artifactId:extension[:classifier]:version} coordinates separated by {@code ;}, where the
 * version is empty ({@code groupId:artifactId:extension:classifier:}) if it is not known.
 */
@Named
@Singleton
public class XMvnShadeListener implements MojoExecutionListener {

    private Path xmvnStateDir = Path.of(".xmvn");

    void setXmvnStateDir(Path xmvnStateDir) {
        this.xmvnStateDir = xmvnStateDir;
    }

    @Override
    public void beforeMojoExecution(MojoExecutionEvent event) {
        // Nothing to do
    }

    @Override
    public void afterExecutionFailure(MojoExecutionEvent event) {
        // Nothing to do
    }

    @Override
    public void afterMojoExecutionSuccess(MojoExecutionEvent event) {
        MojoExecution execution = event.getExecution();
        if ("org.apache.maven.plugins".equals(execution.getGroupId())
                && "maven-shade-plugin".equals(execution.getArtifactId())
                && "shade".equals(execution.getGoal())) {
            shaded(event.getMojo(), event.getProject(), getReactorIds(event.getSession()));
        }
    }

    private static Set<String> getReactorIds(MavenSession session) {
        Set<String> ids = new HashSet<>();
        if (session != null && session.getProjects() != null) {
            for (MavenProject project : session.getProjects()) {
                ids.add(
                        project.getGroupId()
                                + ":"
                                + project.getArtifactId()
                                + ":"
                                + project.getVersion());
            }
        }
        return ids;
    }

    void shaded(Object mojo, MavenProject project, Set<String> reactorIds) {
        ShadedArtifacts shaded = getShadedArtifacts(mojo, project, reactorIds);
        if (shaded.bundled.isEmpty()) {
            return;
        }
        String classifier = "";
        if (Boolean.TRUE.equals(getBeanField(mojo, "shadedArtifactAttached"))) {
            Object shadedClassifierName = getBeanField(mojo, "shadedClassifierName");
            classifier = shadedClassifierName != null ? shadedClassifierName.toString() : "shaded";
        }
        String suffix = classifier.isEmpty() ? "" : "." + classifier;
        addProjectProperty(project, "bundledArtifacts" + suffix, shaded.bundled);
        if (!shaded.promoted.isEmpty()) {
            addProjectProperty(project, "promotedArtifacts" + suffix, shaded.promoted);
        }
    }

    private static Object getBeanObject(Object bean, String getterName) {
        try {
            for (Class<?> clazz = bean.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
                try {
                    Method getter = clazz.getDeclaredMethod(getterName);
                    getter.setAccessible(true);
                    return getter.invoke(bean);
                } catch (NoSuchMethodException e) {
                    // Try superclass
                }
            }
            return null;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed to get bean property", e);
        }
    }

    private static Object getBeanField(Object bean, String fieldName) {
        try {
            for (Class<?> clazz = bean.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
                try {
                    Field field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    return field.get(bean);
                } catch (NoSuchFieldException e) {
                    // Try superclass
                }
            }
            return null;
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed to get bean field", e);
        }
    }

    /** Matches the value against a pattern with {@code *} and {@code ?} wildcards. */
    private static boolean matches(String value, String pattern) {
        StringBuilder regex = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else {
                if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                    regex.append('\\');
                }
                regex.append(c);
            }
        }
        return value.matches(regex.toString());
    }

    /** Same pattern format as maven-shade-plugin ArtifactId: {@code g[:a[[:type]:classifier]]}. */
    private static boolean matchesPattern(
            String groupId, String artifactId, String type, String classifier, String pattern) {
        String[] tokens = pattern.split(":", -1);
        String patternGroupId = tokens.length > 0 ? tokens[0] : "";
        String patternArtifactId = tokens.length > 1 ? tokens[1] : "*";
        String patternType = tokens.length > 3 ? tokens[2] : "*";
        String patternClassifier =
                tokens.length > 3 ? tokens[3] : (tokens.length > 2 ? tokens[2] : "*");

        return matches(groupId, patternGroupId)
                && matches(artifactId, patternArtifactId)
                && matches(type, patternType)
                && matches(classifier, patternClassifier);
    }

    private static boolean isSelected(
            Artifact artifact, Set<String> includes, Set<String> excludes, String groupPrefix) {
        String groupId = artifact.getGroupId();
        String artifactId = artifact.getArtifactId();
        String type = artifact.getType() != null ? artifact.getType() : "";
        String classifier = artifact.getClassifier() != null ? artifact.getClassifier() : "";
        boolean hasGroupPrefix = groupPrefix != null && !groupPrefix.isEmpty();

        boolean included = includes.isEmpty() && !hasGroupPrefix;
        for (String pattern : includes) {
            if (matchesPattern(groupId, artifactId, type, classifier, pattern)) {
                included = true;
                break;
            }
        }
        if (!included && hasGroupPrefix && matches(groupId, groupPrefix + "*")) {
            included = true;
        }
        if (!included) {
            return false;
        }

        for (String pattern : excludes) {
            if (matchesPattern(groupId, artifactId, type, classifier, pattern)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the version of the artifact as it was built, or {@code null} if it can not be
     * determined.
     *
     * <p>The version of a resolved Maven artifact is the version requested by the POM, which XMvn
     * may satisfy with an artifact of a different version, so it is only trusted for reactor
     * artifacts.
     */
    private static String resolveVersion(Artifact artifact, Set<String> reactorIds) {
        File file = artifact.getFile();
        if (file != null && file.isFile()) {
            String path =
                    "META-INF/maven/"
                            + artifact.getGroupId()
                            + "/"
                            + artifact.getArtifactId()
                            + "/pom.properties";
            try (JarFile jar = new JarFile(file)) {
                JarEntry entry = jar.getJarEntry(path);
                if (entry != null) {
                    Properties properties = new Properties();
                    try (InputStream stream = jar.getInputStream(entry)) {
                        properties.load(stream);
                    }
                    String version = properties.getProperty("version");
                    if (version != null && !version.isEmpty()) {
                        return version;
                    }
                }
            } catch (IOException e) {
                // Not a JAR, fall through
            }
        }
        if (reactorIds.contains(
                artifact.getGroupId()
                        + ":"
                        + artifact.getArtifactId()
                        + ":"
                        + artifact.getVersion())) {
            return artifact.getVersion();
        }
        return null;
    }

    private static String toCoordinates(Artifact artifact, String version) {
        String extension = artifact.getType();
        String classifier = artifact.getClassifier();
        if (artifact.getArtifactHandler() != null) {
            extension = artifact.getArtifactHandler().getExtension();
            if (classifier == null || classifier.isEmpty()) {
                classifier = artifact.getArtifactHandler().getClassifier();
            }
        }
        if (classifier == null) {
            classifier = "";
        }
        if (version == null) {
            return artifact.getGroupId()
                    + ":"
                    + artifact.getArtifactId()
                    + ":"
                    + extension
                    + ":"
                    + classifier
                    + ":";
        }
        return org.fedoraproject.xmvn.artifact.Artifact.of(
                        artifact.getGroupId(),
                        artifact.getArtifactId(),
                        extension,
                        classifier,
                        version)
                .toString();
    }

    /** Artifacts shaded into a project artifact. */
    static final class ShadedArtifacts {
        /** Coordinates of the bundled artifacts. */
        final Set<String> bundled = new LinkedHashSet<>();

        /**
         * Coordinates of runtime artifacts that were only reachable through bundled dependencies,
         * but are not bundled themselves, so they have to become direct dependencies.
         */
        final Set<String> promoted = new LinkedHashSet<>();
    }

    private static Set<String> getStrings(Object bean, String getterName) {
        Set<String> result = new LinkedHashSet<>();
        if (bean != null && getBeanObject(bean, getterName) instanceof Collection<?> values) {
            for (Object value : values) {
                result.add(String.valueOf(value));
            }
        }
        return result;
    }

    static ShadedArtifacts getShadedArtifacts(
            Object mojo, MavenProject project, Set<String> reactorIds) {
        ShadedArtifacts result = new ShadedArtifacts();

        // Nothing replaces the project artifact if shading is skipped or the
        // shaded JAR goes to a separate outputFile
        if (Boolean.TRUE.equals(getBeanField(mojo, "skip"))
                || getBeanField(mojo, "outputFile") != null) {
            return result;
        }

        Object artifactSet = getBeanField(mojo, "artifactSet");
        Set<String> includes = getStrings(artifactSet, "getIncludes");
        Set<String> excludes = getStrings(artifactSet, "getExcludes");
        String groupPrefix = (String) getBeanField(mojo, "shadedGroupFilter");

        Set<String> bundledIds = new HashSet<>();
        List<Artifact> notBundled = new ArrayList<>();
        for (Artifact artifact : project.getArtifacts()) {
            if (!"pom".equals(artifact.getType())
                    && isSelected(artifact, includes, excludes, groupPrefix)) {
                result.bundled.add(toCoordinates(artifact, resolveVersion(artifact, reactorIds)));
                bundledIds.add(artifact.getId());
            } else {
                notBundled.add(artifact);
            }
        }

        // The dependency trail starts with the project, followed by its direct
        // dependency. Direct dependencies stay in the model, so only transitive
        // dependencies whose whole path is bundled lose their requirement.
        for (Artifact artifact : notBundled) {
            String scope = artifact.getScope();
            if (scope != null && !"compile".equals(scope) && !"runtime".equals(scope)) {
                continue;
            }
            List<String> trail = artifact.getDependencyTrail();
            if (trail == null || trail.size() < 3) {
                continue;
            }
            if (bundledIds.containsAll(trail.subList(1, trail.size() - 1))) {
                result.promoted.add(toCoordinates(artifact, artifact.getVersion()));
            }
        }

        Object extraArtifacts = getBeanField(mojo, "extraArtifacts");
        if (extraArtifacts instanceof Collection<?> items) {
            for (Object item : items) {
                try {
                    result.bundled.add(
                            org.fedoraproject.xmvn.artifact.Artifact.of(String.valueOf(item))
                                    .toString());
                } catch (IllegalArgumentException e) {
                    // Not valid coordinates, ignore
                }
            }
        }

        return result;
    }

    /*
     * Synchronized because this singleton is shared by all modules of the reactor, which may be
     * built by parallel threads (mvn -T). Each call reads, updates and rewrites the whole
     * properties file, so concurrent calls could lose each other's updates.
     */
    private synchronized void addProjectProperty(
            MavenProject project, String key, Set<String> values) {
        try {
            Files.createDirectories(xmvnStateDir);
            Path propertiesFile = xmvnStateDir.resolve("properties");
            Properties properties = new Properties();
            if (Files.exists(propertiesFile)) {
                try (InputStream stream = Files.newInputStream(propertiesFile)) {
                    properties.load(stream);
                }
            }

            String propertyKey =
                    project.getGroupId()
                            + "/"
                            + project.getArtifactId()
                            + "/"
                            + project.getVersion()
                            + "/"
                            + key;
            // Merge with previous executions of the same project
            Set<String> merged = new LinkedHashSet<>();
            String previous = properties.getProperty(propertyKey);
            if (previous != null) {
                for (String item : previous.split(";")) {
                    if (!item.isEmpty()) {
                        merged.add(item);
                    }
                }
            }
            merged.addAll(values);
            properties.setProperty(propertyKey, String.join(";", merged));

            try (OutputStream stream = Files.newOutputStream(propertiesFile)) {
                properties.store(stream, "XMvn project properties");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to write XMvn project properties", e);
        }
    }
}
