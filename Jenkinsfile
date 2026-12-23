// Multibranch pipeline. A release is a TAG, never a branch (Maven "CI Friendly Versions"):
//
//   branch build (master, release/*, bugfix/*, ...)  .mvn/maven.config's revision, which must be a
//                                                    SNAPSHOT on every branch      -> mvn clean verify
//   tag build    v1.2.3                              -Drevision=1.2.3             -> mvn clean deploy
//
// No branch ever commits a release version, so an upmerge cannot turn master into one; if a
// non-SNAPSHOT revision does land in .mvn/maven.config, the branch build fails here. The
// enforcer tightens on its own for the tag build (requireReleaseDeps onlyWhenRelease).
pipeline {
    agent any

    // The build needs JDK 25 and Maven 3.9 (CLAUDE.md §1). Uncomment with the tool names
    // configured under Manage Jenkins -> Tools, or provide them on the agent's PATH.
    // tools {
    //     jdk 'jdk-25'
    //     maven 'maven-3.9'
    // }

    options {
        timestamps()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '20'))
    }

    stages {
        stage('Version') {
            steps {
                script {
                    if (env.TAG_NAME) {
                        if (!(env.TAG_NAME ==~ /v\d+\.\d+\.\d+/)) {
                            error "Release tags look like v1.2.3, got ${env.TAG_NAME}"
                        }
                        env.REVISION = env.TAG_NAME.substring(1)
                    } else {
                        // Last -Drevision wins, as in Maven.
                        env.REVISION = sh(returnStdout: true,
                                script: "sed -n 's/^-Drevision=//p' .mvn/maven.config | tail -1").trim()
                        if (!env.REVISION.endsWith('-SNAPSHOT')) {
                            error "A branch builds a SNAPSHOT, but .mvn/maven.config has revision '${env.REVISION}' " +
                                  "(an upmerge from a release branch?). Releases are tags (v1.2.3) - " +
                                  "set -Drevision=x.y.z-SNAPSHOT in .mvn/maven.config."
                        }
                    }
                    echo "revision=${env.REVISION}"
                }
            }
        }

        stage('Build') {
            when { not { buildingTag() } }
            steps {
                sh 'mvn -B clean verify'
            }
        }

        stage('Release') {
            when { buildingTag() }
            steps {
                // No <distributionManagement> in the poms yet: set RELEASE_REPOSITORY in Jenkins
                // as id::url (the id's credentials in the agent's settings.xml), or add one.
                sh '''
                    mvn -B clean deploy -Drevision="$REVISION" \
                        ${RELEASE_REPOSITORY:+-DaltDeploymentRepository="$RELEASE_REPOSITORY"}
                '''
            }
        }
    }

    post {
        always {
            junit allowEmptyResults: true, testResults: '**/target/surefire-reports/*.xml'
        }
    }
}
