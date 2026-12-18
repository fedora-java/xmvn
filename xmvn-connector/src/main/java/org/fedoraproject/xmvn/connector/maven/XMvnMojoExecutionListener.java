/*-
 * Copyright (c) 2014-2024 Red Hat, Inc.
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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.maven.plugin.BuildPluginManager;
import org.apache.maven.plugin.LegacySupport;
import org.apache.maven.plugin.MavenPluginManager;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;

import org.fedoraproject.xmvn.resolver.ResolutionRequest;
import org.fedoraproject.xmvn.resolver.ResolutionResult;

/**
 * Listens to various MOJO executions and captures useful information.
 * 
 * @author Mikolaj Izdebski
 */
@Named
@Singleton
public class XMvnMojoExecutionListener
    implements ResolutionListener
{
    private static class MojoGoal
    {
        private final String groupId;

        private final String artifactId;

        private final String goal;

        MojoGoal( String groupId, String artifactId, String goal )
        {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.goal = goal;
        }

        boolean equals( MojoExecution execution )
        {
            return execution.getGroupId().equals( groupId ) && execution.getArtifactId().equals( artifactId )
                && execution.getGoal().equals( goal );
        }
    }

    private static final MojoGoal JAVADOC_AGGREGATE = new MojoGoal( "org.apache.maven.plugins", //
                                                                    "maven-javadoc-plugin", //
                                                                    "aggregate" );

    private static final MojoGoal MAVEN_COMPILE = new MojoGoal( "org.apache.maven.plugins", //
                                                                "maven-compiler-plugin", //
                                                                "compile" );

    private static final MojoGoal TYCHO_COMPILE = new MojoGoal( "org.eclipse.tycho", //
                                                                "tycho-compiler-plugin", //
                                                                "compile" );

    private static final MojoGoal MAVEN_SHADE = new MojoGoal( "org.apache.maven.plugins", //
                                                              "maven-shade-plugin", //
                                                              "shade" );

    private static final MojoGoal XMVN_BUILDDEP = new MojoGoal( "org.fedoraproject.xmvn", //
                                                                "xmvn-mojo", //
                                                                "builddep" );

    private static final MojoGoal XMVN_JAVADOC = new MojoGoal( "org.fedoraproject.xmvn", //
                                                               "xmvn-mojo", //
                                                               "javadoc" );

    private MavenPluginManager mavenPluginManager;

    private LegacySupport legacySupport;

    private Path xmvnStateDir = Paths.get( ".xmvn" );

    void setXmvnStateDir( Path xmvnStateDir )
    {
        this.xmvnStateDir = xmvnStateDir;
    }

    private Object dispatchBuildPluginManagerMethodCall( @SuppressWarnings( "unused" ) Object proxy, Method method,
                                                         Object[] args )
        throws Throwable
    {
        Object ret = method.invoke( mavenPluginManager, args );

        if ( "getConfiguredMojo".equals( method.getName() ) )
        {
            beforeMojoExecution( ret, (MojoExecution) args[2] );
        }
        else if ( "releaseMojo".equals( method.getName() ) )
        {
            afterMojoExecution( args[0], (MojoExecution) args[1], legacySupport.getSession().getCurrentProject() );
        }

        return ret;
    }

    XMvnMojoExecutionListener()
    {
    }

    @Inject
    public XMvnMojoExecutionListener( BuildPluginManager buildPluginManager, MavenPluginManager mavenPluginManager,
                                      LegacySupport legacySupport )
    {
        this.mavenPluginManager = mavenPluginManager;
        this.legacySupport = legacySupport;

        Object proxy = Proxy.newProxyInstance( XMvnMojoExecutionListener.class.getClassLoader(),
                                               new Class<?>[] { MavenPluginManager.class },
                                               this::dispatchBuildPluginManagerMethodCall );
        trySetBeanProperty( buildPluginManager, "mavenPluginManager", proxy );
    }

    private final List<String[]> resolutions = new ArrayList<>();

    private static Object getBeanObject( Object bean, String... getterNames )
    {
        try
        {
            for ( String getterName : getterNames )
            {
                for ( Class<?> clazz = bean.getClass(); clazz != null; clazz = clazz.getSuperclass() )
                {
                    try
                    {
                        Method getter = clazz.getDeclaredMethod( getterName );
                        getter.setAccessible( true );
                        Object value = getter.invoke( bean );
                        if ( value != null )
                        {
                            return value;
                        }
                    }
                    catch ( NoSuchMethodException e )
                    {
                    }
                }
            }
            return null;
        }
        catch ( ReflectiveOperationException e )
        {
            throw new RuntimeException( "Failed to get bean property", e );
        }
    }

    private static String getBeanProperty( Object bean, String... getterNames )
    {
        Object value = getBeanObject( bean, getterNames );
        return value != null ? value.toString() : null;
    }

    private static Object getBeanField( Object bean, String... fieldNames )
    {
        try
        {
            for ( String fieldName : fieldNames )
            {
                for ( Class<?> clazz = bean.getClass(); clazz != null; clazz = clazz.getSuperclass() )
                {
                    try
                    {
                        Field field = clazz.getDeclaredField( fieldName );
                        field.setAccessible( true );
                        return field.get( bean );
                    }
                    catch ( NoSuchFieldException e )
                    {
                    }
                }
            }
            return null;
        }
        catch ( ReflectiveOperationException e )
        {
            throw new RuntimeException( "Failed to get bean field", e );
        }
    }

    private static boolean matches( String value, String pattern )
    {
        StringBuilder regex = new StringBuilder();
        for ( int i = 0; i < pattern.length(); i++ )
        {
            char c = pattern.charAt( i );
            if ( c == '*' )
            {
                regex.append( ".*" );
            }
            else if ( c == '?' )
            {
                regex.append( '.' );
            }
            else
            {
                if ( "\\.[]{}()+-^$|".indexOf( c ) >= 0 )
                {
                    regex.append( '\\' );
                }
                regex.append( c );
            }
        }
        return value.matches( regex.toString() );
    }

    private static boolean matchesPattern( String groupId, String artifactId, String type, String classifier,
                                           String pattern )
    {
        String[] tokens = pattern.split( ":", -1 );
        String patternGroupId = tokens.length > 0 ? tokens[0] : "";
        String patternArtifactId = tokens.length > 1 ? tokens[1] : "*";
        String patternType = tokens.length > 3 ? tokens[2] : "*";
        String patternClassifier =
            tokens.length > 3 ? tokens[3] : ( tokens.length > 2 ? tokens[2] : "*" );

        return matches( groupId, patternGroupId ) && matches( artifactId, patternArtifactId )
            && matches( type, patternType ) && matches( classifier, patternClassifier );
    }

    private static boolean isSelected( org.apache.maven.artifact.Artifact artifact, Set<String> includes,
                                       Set<String> excludes, String groupPrefix )
    {
        String groupId = artifact.getGroupId();
        String artifactId = artifact.getArtifactId();
        String type = artifact.getType() != null ? artifact.getType() : "";
        String classifier = artifact.getClassifier() != null ? artifact.getClassifier() : "";

        boolean hasIncludes = !includes.isEmpty() || ( groupPrefix != null && !groupPrefix.isEmpty() );
        boolean included = !hasIncludes;

        for ( String pattern : includes )
        {
            if ( matchesPattern( groupId, artifactId, type, classifier, pattern ) )
            {
                included = true;
                break;
            }
        }
        if ( !included && groupPrefix != null && !groupPrefix.isEmpty() && matches( groupId, groupPrefix + "*" ) )
        {
            included = true;
        }

        if ( !included )
        {
            return false;
        }

        for ( String pattern : excludes )
        {
            if ( matchesPattern( groupId, artifactId, type, classifier, pattern ) )
            {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns the version of the artifact as it was built, or {@code null} if it can not be determined.
     * <p>
     * The version of a resolved Maven artifact is the version requested by the POM, which XMvn may satisfy with an
     * artifact of a different version, so it is only trusted for reactor artifacts.
     */
    private static String resolveVersion( org.apache.maven.artifact.Artifact artifact, Set<String> reactorIds )
    {
        File file = artifact.getFile();
        if ( file != null && file.isFile() )
        {
            String path = "META-INF/maven/" + artifact.getGroupId() + "/" + artifact.getArtifactId()
                + "/pom.properties";
            try ( JarFile jar = new JarFile( file ) )
            {
                JarEntry entry = jar.getJarEntry( path );
                if ( entry != null )
                {
                    Properties properties = new Properties();
                    try ( InputStream stream = jar.getInputStream( entry ) )
                    {
                        properties.load( stream );
                    }
                    String version = properties.getProperty( "version" );
                    if ( version != null && !version.isEmpty() )
                    {
                        return version;
                    }
                }
            }
            catch ( IOException e )
            {
            }
        }
        if ( reactorIds.contains( artifact.getGroupId() + ":" + artifact.getArtifactId() + ":"
            + artifact.getVersion() ) )
        {
            return artifact.getVersion();
        }
        return null;
    }

    /**
     * Returns coordinates in the form {@code groupId:artifactId:extension[:classifier]:version}, or
     * {@code groupId:artifactId:extension:classifier:} (with empty version) if the version is {@code null}.
     */
    private static String toCoordinates( org.apache.maven.artifact.Artifact artifact, String version )
    {
        String extension = artifact.getType();
        String classifier = artifact.getClassifier();
        if ( artifact.getArtifactHandler() != null )
        {
            extension = artifact.getArtifactHandler().getExtension();
            if ( classifier == null || classifier.isEmpty() )
            {
                classifier = artifact.getArtifactHandler().getClassifier();
            }
        }
        if ( classifier == null )
        {
            classifier = "";
        }
        if ( version == null )
        {
            return artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + extension + ":" + classifier + ":";
        }
        return new org.fedoraproject.xmvn.artifact.DefaultArtifact( artifact.getGroupId(), artifact.getArtifactId(),
                                                                    extension, classifier, version ).toString();
    }

    /**
     * Artifacts shaded into a project artifact.
     */
    static final class ShadedArtifacts
    {
        /** Coordinates of the bundled artifacts. */
        final Set<String> bundled = new LinkedHashSet<>();

        /**
         * Coordinates of runtime artifacts that were only reachable through bundled dependencies, but are not bundled
         * themselves, so they have to become direct dependencies.
         */
        final Set<String> promoted = new LinkedHashSet<>();
    }

    private static ShadedArtifacts getShadedArtifacts( Object mojo, MavenProject project, Set<String> reactorIds )
    {
        ShadedArtifacts result = new ShadedArtifacts();

        // Nothing replaces the project artifact if shading is skipped or the
        // shaded JAR goes to a separate outputFile
        if ( Boolean.TRUE.equals( getBeanField( mojo, "skip" ) ) || getBeanField( mojo, "outputFile" ) != null )
        {
            return result;
        }

        Set<String> includes = new LinkedHashSet<>();
        Set<String> excludes = new LinkedHashSet<>();
        Object artifactSet = getBeanField( mojo, "artifactSet" );
        if ( artifactSet != null )
        {
            Object value = getBeanObject( artifactSet, "getIncludes" );
            if ( value instanceof Collection<?> )
            {
                for ( Object item : (Collection<?>) value )
                {
                    includes.add( String.valueOf( item ) );
                }
            }
            value = getBeanObject( artifactSet, "getExcludes" );
            if ( value instanceof Collection<?> )
            {
                for ( Object item : (Collection<?>) value )
                {
                    excludes.add( String.valueOf( item ) );
                }
            }
        }

        String groupPrefix = (String) getBeanField( mojo, "shadedGroupFilter" );

        Set<String> bundledIds = new HashSet<>();
        List<org.apache.maven.artifact.Artifact> notBundled = new ArrayList<>();
        for ( org.apache.maven.artifact.Artifact artifact : project.getArtifacts() )
        {
            if ( !"pom".equals( artifact.getType() ) && isSelected( artifact, includes, excludes, groupPrefix ) )
            {
                result.bundled.add( toCoordinates( artifact, resolveVersion( artifact, reactorIds ) ) );
                bundledIds.add( artifact.getId() );
            }
            else
            {
                notBundled.add( artifact );
            }
        }

        // The dependency trail starts with the project, followed by its direct
        // dependency. Direct dependencies stay in the model, so only transitive
        // dependencies whose whole path is bundled lose their requirement.
        for ( org.apache.maven.artifact.Artifact artifact : notBundled )
        {
            String scope = artifact.getScope();
            if ( scope != null && !"compile".equals( scope ) && !"runtime".equals( scope ) )
            {
                continue;
            }
            List<String> trail = artifact.getDependencyTrail();
            if ( trail == null || trail.size() < 3 )
            {
                continue;
            }
            if ( bundledIds.containsAll( trail.subList( 1, trail.size() - 1 ) ) )
            {
                result.promoted.add( toCoordinates( artifact, artifact.getVersion() ) );
            }
        }

        Object extraArtifacts = getBeanField( mojo, "extraArtifacts" );
        if ( extraArtifacts instanceof Collection<?> )
        {
            for ( Object item : (Collection<?>) extraArtifacts )
            {
                try
                {
                    result.bundled.add( new org.fedoraproject.xmvn.artifact.DefaultArtifact( String.valueOf( item ) )
                                            .toString() );
                }
                catch ( IllegalArgumentException e )
                {
                }
            }
        }

        return result;
    }

    private static void trySetBeanProperty( Object bean, String fieldName, Object value )
    {
        try
        {
            for ( Class<?> clazz = bean.getClass(); clazz != null; clazz = clazz.getSuperclass() )
            {
                try
                {
                    Field field = clazz.getDeclaredField( fieldName );
                    field.setAccessible( true );
                    field.set( bean, value );
                    return;
                }
                catch ( NoSuchFieldException e )
                {
                }
            }
        }
        catch ( ReflectiveOperationException e )
        {
            throw new RuntimeException( "Failed to get bean property", e );
        }
    }

    private void createApidocsSymlink( Path javadocDir )
    {
        try
        {
            Path apidocsSymlink = xmvnStateDir.resolve( "apidocs" );

            if ( !Files.exists( xmvnStateDir ) )
            {
                Files.createDirectory( xmvnStateDir );
            }

            if ( Files.isSymbolicLink( apidocsSymlink ) )
            {
                Files.delete( apidocsSymlink );
            }

            if ( Files.isDirectory( javadocDir ) )
            {
                Files.createSymbolicLink( apidocsSymlink, javadocDir );
            }
        }
        catch ( IOException e )
        {
            throw new RuntimeException( "Failed to create apidocs symlink", e );
        }
    }

    /*
     * Synchronized because this singleton is shared by all modules of the reactor, which may be built by parallel
     * threads (mvn -T). Each call reads, updates and rewrites the whole properties file, so concurrent calls could
     * lose each other's updates.
     */
    private synchronized void setProjectProperty( MavenProject project, String key, String value )
    {
        Properties properties = new Properties();

        try
        {
            Path propertiesFile = xmvnStateDir.resolve( "properties" );

            if ( !Files.exists( xmvnStateDir ) )
            {
                Files.createDirectory( xmvnStateDir );
            }

            if ( Files.exists( propertiesFile ) )
            {
                try ( InputStream stream = Files.newInputStream( propertiesFile ) )
                {
                    properties.load( stream );
                }
            }

            String projectKey = project.getGroupId() + "/" + project.getArtifactId() + "/" + project.getVersion();
            String propertyKey = projectKey + "/" + key;
            boolean isList = key.startsWith( "bundledArtifacts" ) || key.startsWith( "promotedArtifacts" );
            if ( isList && properties.containsKey( propertyKey ) )
            {
                Set<String> merged = new LinkedHashSet<>();
                for ( String item : properties.getProperty( propertyKey ).split( ";" ) )
                {
                    if ( !item.isEmpty() )
                    {
                        merged.add( item );
                    }
                }
                for ( String item : value.split( ";" ) )
                {
                    if ( !item.isEmpty() )
                    {
                        merged.add( item );
                    }
                }
                value = String.join( ";", merged );
            }
            properties.setProperty( propertyKey, value );

            try ( OutputStream stream = Files.newOutputStream( propertiesFile ) )
            {
                properties.store( stream, "XMvn project properties" );
            }
        }
        catch ( IOException e )
        {
            throw new RuntimeException( "Failed to set project property", e );
        }
    }

    private Set<String> getReactorIds()
    {
        Set<String> ids = new HashSet<>();
        if ( legacySupport != null && legacySupport.getSession() != null
            && legacySupport.getSession().getProjects() != null )
        {
            for ( MavenProject reactorProject : legacySupport.getSession().getProjects() )
            {
                ids.add( reactorProject.getGroupId() + ":" + reactorProject.getArtifactId() + ":"
                    + reactorProject.getVersion() );
            }
        }
        return ids;
    }

    void afterMojoExecution( Object mojo, MojoExecution execution, MavenProject project )
    {
        if ( JAVADOC_AGGREGATE.equals( execution ) || XMVN_JAVADOC.equals( execution ) )
        {
            String javadocDir = getBeanProperty( mojo, "getReportOutputDirectory", "getOutputDir" );
            if ( javadocDir != null )
            {
                createApidocsSymlink( Paths.get( javadocDir ) );
            }
        }
        else if ( MAVEN_COMPILE.equals( execution ) || TYCHO_COMPILE.equals( execution ) )
        {
            String target = getBeanProperty( mojo, "getRelease", "getReleaseLevel", "getTarget", "getTargetLevel" );
            if ( target != null )
            {
                setProjectProperty( project, "compilerTarget", target );
            }
        }
        else if ( MAVEN_SHADE.equals( execution ) )
        {
            ShadedArtifacts shaded = getShadedArtifacts( mojo, project, getReactorIds() );
            if ( !shaded.bundled.isEmpty() )
            {
                String classifier = "";
                if ( Boolean.TRUE.equals( getBeanField( mojo, "shadedArtifactAttached" ) ) )
                {
                    Object shadedClassifierName = getBeanField( mojo, "shadedClassifierName" );
                    classifier = shadedClassifierName != null ? shadedClassifierName.toString() : "shaded";
                }
                String suffix = classifier.isEmpty() ? "" : "." + classifier;
                setProjectProperty( project, "bundledArtifacts" + suffix, String.join( ";", shaded.bundled ) );
                if ( !shaded.promoted.isEmpty() )
                {
                    setProjectProperty( project, "promotedArtifacts" + suffix, String.join( ";", shaded.promoted ) );
                }
            }
        }
    }

    void beforeMojoExecution( Object mojo, MojoExecution execution )
    {
        // Disable doclint
        if ( JAVADOC_AGGREGATE.equals( execution ) )
        {
            // maven-javadoc-plugin < 3.0.0
            trySetBeanProperty( mojo, "additionalparam", "-Xdoclint:none" );
            // maven-javadoc-plugin >= 3.0.0
            trySetBeanProperty( mojo, "additionalOptions", new String[] { "-Xdoclint:none" } );
        }
        else if ( XMVN_BUILDDEP.equals( execution ) )
        {
            trySetBeanProperty( mojo, "resolutions", Collections.unmodifiableList( new ArrayList<>( resolutions ) ) );
        }
    }

    @Override
    public void resolutionRequested( ResolutionRequest request )
    {
        // Nothing to do
    }

    @Override
    public void resolutionCompleted( ResolutionRequest request, ResolutionResult result )
    {
        if ( result.getArtifactPath() != null )
        {
            String[] tuple =
                new String[] { request.getArtifact().toString(), result.getCompatVersion(), result.getNamespace() };
            resolutions.add( tuple );
        }
    }
}
