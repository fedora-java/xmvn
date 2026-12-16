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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import org.apache.maven.model.Dependency;
import org.easymock.EasyMock;
import org.junit.jupiter.api.Test;

import org.fedoraproject.xmvn.artifact.Artifact;
import org.fedoraproject.xmvn.deployer.DependencyDescriptor;
import org.fedoraproject.xmvn.deployer.DeploymentRequest;
import org.fedoraproject.xmvn.deployer.DeploymentResult;

/**
 * Test that bundled dependencies are dropped from the installed metadata and that dependencies only reachable
 * through bundled ones are added.
 */
public class BundledDependenciesInstallationTest
    extends AbstractInstallMojoTest
{
    @Override
    protected File getArtifactFile()
        throws Exception
    {
        Path jar = Files.createTempFile( "xmvn-test", ".jar" );
        jar.toFile().deleteOnExit();
        return jar.toFile();
    }

    private static Dependency dependency( String groupId, String artifactId, String version, String scope )
    {
        Dependency dependency = new Dependency();
        dependency.setGroupId( groupId );
        dependency.setArtifactId( artifactId );
        dependency.setVersion( version );
        dependency.setScope( scope );
        return dependency;
    }

    private static List<String> dependencies( DeploymentRequest request )
    {
        List<String> result = new ArrayList<>();
        for ( DependencyDescriptor descriptor : request.getDependencies() )
        {
            result.add( descriptor.getDependencyArtifact().toString() );
        }
        return result;
    }

    @Test
    public void testParseArtifactList()
    {
        List<Artifact> artifacts =
            InstallMojo.parseArtifactList( "g:a:jar:1;g:b:jar:tests:2;g:c:jar::;g:d:pom:cla:;invalid" );
        assertEquals( 4, artifacts.size() );
        assertEquals( "g:a:jar:1", artifacts.get( 0 ).toString() );
        assertEquals( "tests", artifacts.get( 1 ).getClassifier() );
        assertEquals( "2", artifacts.get( 1 ).getVersion() );
        assertEquals( "g:c:jar:SYSTEM", artifacts.get( 2 ).toString() );
        assertEquals( "cla", artifacts.get( 3 ).getClassifier() );
        assertEquals( "pom", artifacts.get( 3 ).getExtension() );
        assertEquals( Collections.emptyList(), InstallMojo.parseArtifactList( null ) );
    }

    @Test
    public void testBundledDependenciesAreReplaced()
        throws Exception
    {
        Path stateDir = Paths.get( ".xmvn" );
        Path propertiesFile = stateDir.resolve( "properties" );
        assertFalse( Files.exists( propertiesFile ), "Test would overwrite " + propertiesFile.toAbsolutePath() );

        Properties properties = new Properties();
        properties.setProperty( "test-gid/test-aid/test-version/bundledArtifacts",
                                "com.ongres.scram:scram-client:jar:3.4;com.ongres.scram:scram-common:jar::" );
        properties.setProperty( "test-gid/test-aid/test-version/promotedArtifacts",
                                "org.promoted:promoted:jar:1;org.kept:kept:jar:2" );
        Files.createDirectories( stateDir );
        try ( OutputStream stream = Files.newOutputStream( propertiesFile ) )
        {
            properties.store( stream, null );
        }

        try
        {
            setMojoMockExpectations();
            getProject().setArtifact( getArtifact() );
            getProject().setFile( new File( "/some/non/existent/pom.xml" ) );
            getProject().getModel().setDependencies( Arrays.asList( dependency( "com.ongres.scram", "scram-client",
                                                                                "3.2", null ),
                                                                    dependency( "org.kept", "kept", "2", "compile" ),
                                                                    dependency( "org.junit", "junit", "5", "test" ) ) );

            List<DeploymentRequest> requests = new ArrayList<>();
            DeploymentResult result = EasyMock.createNiceMock( DeploymentResult.class );
            EasyMock.replay( result );

            InstallMojo mojo = new InstallMojo( request ->
            {
                requests.add( request );
                return result;
            }, getLogger() );
            mojo.setReactorProjects( Collections.singletonList( getProject() ) );
            mojo.execute();

            assertEquals( 2, requests.size() );

            DeploymentRequest jar = requests.get( 0 );
            assertEquals( "jar", jar.getArtifact().getExtension() );
            assertEquals( "com.ongres.scram:scram-client:jar:3.4;com.ongres.scram:scram-common:jar::",
                          jar.getProperty( "bundledArtifacts" ) );
            assertEquals( Arrays.asList( "org.kept:kept:jar:2", "org.promoted:promoted:jar:1" ),
                          dependencies( jar ) );

            DeploymentRequest pom = requests.get( 1 );
            assertEquals( "pom", pom.getArtifact().getExtension() );
            assertNull( pom.getProperty( "bundledArtifacts" ) );
            assertEquals( Arrays.asList( "org.kept:kept:jar:2", "org.promoted:promoted:jar:1" ),
                          dependencies( pom ) );

            verifyMojoMocks();
        }
        finally
        {
            Files.deleteIfExists( propertiesFile );
            Files.deleteIfExists( stateDir );
        }
    }
}
