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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.easymock.EasyMock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests recording of artifacts bundled by maven-shade-plugin.
 */
public class ShadeBundledArtifactsTest
{
    /** Mirrors the fields of maven-shade-plugin ArtifactSet. */
    public static class FakeArtifactSet
    {
        private Set<String> includes = new LinkedHashSet<>();

        private Set<String> excludes = new LinkedHashSet<>();

        public Set<String> getIncludes()
        {
            return includes;
        }

        public Set<String> getExcludes()
        {
            return excludes;
        }
    }

    /** Mirrors the fields of maven-shade-plugin ShadeMojo read by the listener. */
    public static class FakeShadeMojo
    {
        FakeArtifactSet artifactSet;

        String shadedGroupFilter;

        boolean shadedArtifactAttached;

        String shadedClassifierName = "shaded";

        File outputFile;

        boolean skip;

        List<String> extraArtifacts;
    }

    private Path stateDir;

    private XMvnMojoExecutionListener listener;

    private MojoExecution exec;

    private MavenProject project;

    @BeforeEach
    public void setUp( @TempDir Path tempDir )
        throws Exception
    {
        stateDir = tempDir.resolve( "xmvn" );
        listener = new XMvnMojoExecutionListener();
        listener.setXmvnStateDir( stateDir );

        exec = EasyMock.createNiceMock( MojoExecution.class );
        EasyMock.expect( exec.getGroupId() ).andStubReturn( "org.apache.maven.plugins" );
        EasyMock.expect( exec.getArtifactId() ).andStubReturn( "maven-shade-plugin" );
        EasyMock.expect( exec.getGoal() ).andStubReturn( "shade" );
        EasyMock.replay( exec );

        project = new MavenProject();
        project.setGroupId( "org.example" );
        project.setArtifactId( "app" );
        project.setVersion( "1.0" );

        // app -> foo -> bar -> qux
        // app -> foo-extra
        // app -> bar-bom (pom)
        Artifact foo = artifact( "com.foo", "foo", "1.2", "jar", null );
        foo.setFile( jarWithVersion( tempDir, "com.foo", "foo", "1.3" ) );
        Artifact fooExtra = artifact( "com.foo", "foo-extra", "1.2", "jar", null );
        Artifact bar = artifact( "org.bar", "bar", "2.0-SNAPSHOT", "jar", null );
        Artifact qux = artifact( "net.qux", "qux", "4", "jar", null );
        Artifact barBom = artifact( "org.bar", "bar-bom", "2.0", "pom", null );

        String app = "org.example:app:jar:1.0";
        foo.setDependencyTrail( Arrays.asList( app, foo.getId() ) );
        fooExtra.setDependencyTrail( Arrays.asList( app, fooExtra.getId() ) );
        bar.setDependencyTrail( Arrays.asList( app, foo.getId(), bar.getId() ) );
        qux.setDependencyTrail( Arrays.asList( app, foo.getId(), bar.getId(), qux.getId() ) );
        barBom.setDependencyTrail( Arrays.asList( app, barBom.getId() ) );

        Set<Artifact> artifacts = new LinkedHashSet<>();
        artifacts.add( foo );
        artifacts.add( fooExtra );
        artifacts.add( bar );
        artifacts.add( qux );
        artifacts.add( barBom );
        project.setArtifacts( artifacts );
    }

    private static Artifact artifact( String groupId, String artifactId, String version, String type,
                                      String classifier )
    {
        return new DefaultArtifact( groupId, artifactId, version, "compile", type, classifier,
                                    new DefaultArtifactHandler( type ) );
    }

    private static File jarWithVersion( Path dir, String groupId, String artifactId, String version )
        throws Exception
    {
        Path jar = dir.resolve( artifactId + ".jar" );
        try ( OutputStream file = Files.newOutputStream( jar ); JarOutputStream stream = new JarOutputStream( file ) )
        {
            stream.putNextEntry( new JarEntry( "META-INF/maven/" + groupId + "/" + artifactId + "/pom.properties" ) );
            Properties properties = new Properties();
            properties.setProperty( "groupId", groupId );
            properties.setProperty( "artifactId", artifactId );
            properties.setProperty( "version", version );
            properties.store( stream, null );
            stream.closeEntry();
        }
        return jar.toFile();
    }

    private String property( String key )
        throws Exception
    {
        Path file = stateDir.resolve( "properties" );
        if ( !Files.exists( file ) )
        {
            return null;
        }
        Properties properties = new Properties();
        try ( InputStream stream = Files.newInputStream( file ) )
        {
            properties.load( stream );
        }
        return properties.getProperty( "org.example/app/1.0/" + key );
    }

    private static List<String> split( String value )
    {
        return value == null ? null : new ArrayList<>( Arrays.asList( value.split( ";" ) ) );
    }

    @Test
    public void testAllDependenciesBundled()
        throws Exception
    {
        listener.afterMojoExecution( new FakeShadeMojo(), exec, project );

        // Version from pom.properties, others unknown
        assertEquals( Arrays.asList( "com.foo:foo:jar:1.3", "com.foo:foo-extra:jar::", "org.bar:bar:jar::",
                                     "net.qux:qux:jar::" ),
                      split( property( "bundledArtifacts" ) ) );
        // bar-bom is a direct dependency, nothing to promote
        assertNull( property( "promotedArtifacts" ) );
    }

    @Test
    public void testIncludesAndExcludes()
        throws Exception
    {
        FakeShadeMojo mojo = new FakeShadeMojo();
        mojo.artifactSet = new FakeArtifactSet();
        mojo.artifactSet.includes.add( "com.foo:*" );
        mojo.artifactSet.excludes.add( "com.foo:*-extra" );
        mojo.extraArtifacts = Arrays.asList( "net.baz:baz:3" );

        listener.afterMojoExecution( mojo, exec, project );

        assertEquals( Arrays.asList( "com.foo:foo:jar:1.3", "net.baz:baz:jar:3" ),
                      split( property( "bundledArtifacts" ) ) );
        // bar was only reachable through foo; qux is still reachable through bar
        assertEquals( Arrays.asList( "org.bar:bar:jar:2.0-SNAPSHOT" ), split( property( "promotedArtifacts" ) ) );
    }

    @Test
    public void testGroupFilter()
        throws Exception
    {
        FakeShadeMojo mojo = new FakeShadeMojo();
        mojo.shadedGroupFilter = "org.";

        listener.afterMojoExecution( mojo, exec, project );

        assertEquals( Arrays.asList( "org.bar:bar:jar::" ), split( property( "bundledArtifacts" ) ) );
        // bar is reached through foo, which is not bundled
        assertNull( property( "promotedArtifacts" ) );
    }

    @Test
    public void testAttachedArtifactUsesClassifierKey()
        throws Exception
    {
        FakeShadeMojo mojo = new FakeShadeMojo();
        mojo.shadedArtifactAttached = true;
        mojo.shadedClassifierName = "all";
        mojo.artifactSet = new FakeArtifactSet();
        mojo.artifactSet.includes.add( "com.foo:foo" );

        listener.afterMojoExecution( mojo, exec, project );

        assertNull( property( "bundledArtifacts" ) );
        assertNull( property( "promotedArtifacts" ) );
        assertEquals( Arrays.asList( "com.foo:foo:jar:1.3" ), split( property( "bundledArtifacts.all" ) ) );
        assertEquals( Arrays.asList( "org.bar:bar:jar:2.0-SNAPSHOT" ),
                      split( property( "promotedArtifacts.all" ) ) );
    }

    @Test
    public void testMultipleExecutionsAreMerged()
        throws Exception
    {
        FakeShadeMojo first = new FakeShadeMojo();
        first.artifactSet = new FakeArtifactSet();
        first.artifactSet.includes.add( "com.foo:foo" );
        FakeShadeMojo second = new FakeShadeMojo();
        second.artifactSet = new FakeArtifactSet();
        second.artifactSet.includes.add( "net.qux:*" );

        listener.afterMojoExecution( first, exec, project );
        listener.afterMojoExecution( second, exec, project );

        assertEquals( Arrays.asList( "com.foo:foo:jar:1.3", "net.qux:qux:jar::" ),
                      split( property( "bundledArtifacts" ) ) );
    }

    @Test
    public void testSkippedOrSeparateOutputRecordsNothing()
        throws Exception
    {
        FakeShadeMojo skipped = new FakeShadeMojo();
        skipped.skip = true;
        listener.afterMojoExecution( skipped, exec, project );

        FakeShadeMojo separate = new FakeShadeMojo();
        separate.outputFile = new File( "/tmp/shaded.jar" );
        listener.afterMojoExecution( separate, exec, project );

        assertNull( property( "bundledArtifacts" ) );
    }
}
