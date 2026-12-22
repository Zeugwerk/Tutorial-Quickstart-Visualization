#!/usr/bin/env groovy

// A build of a release branch is released to https://zeugwerk.dev/downloads/Zeugwerk Quickstart Visualization/
// when its commit, or the Quickstart release whose bindings it is built on, differs from the newest release of
// its line. A build that Development Kit staging starts takes the bindings of that kit's Quickstart build, as
// before, and is never released.

pipeline {
  agent { label 'GODOT' }
  options {
    disableConcurrentBuilds()
    skipDefaultCheckout(true)
    timeout(time: 15, unit: 'MINUTES')
    copyArtifactPermission("/Zeugwerk-Development-Kit/staging/${env.BRANCH_NAME.replace('/', '%2F')}")
  }

  triggers {
    pollSCM '@monthly'
  }

  stages {
    stage('Configure') {
      steps {
        script {
          def git = checkout scm
          env.COMMIT = git.GIT_COMMIT
          env.REPOSITORY = git.GIT_URL
          env.RELEASE_FOLDER = 'Zeugwerk Quickstart Visualization'
          env.QUICKSTART_FOLDER = 'Zeugwerk Quickstart'
          env.RELEASE = 'false'
          env.QUICKSTART_VERSION = ''

          // increment version
          env.version = increment_version fallback: '0.0.0.0'
          currentBuild.displayName = env.version

          def kitBuild = false
          for (def upstreamBuild : currentBuild.upstreamBuilds ?: []) {
            if (upstreamBuild.getFullProjectName().startsWith('Zeugwerk-Development-Kit/')) {
              kitBuild = true
            }
          }

          dir("bindings/Tutorial_Quickstart") {
            if (kitBuild) {
              // bindings of the kit's own Quickstart build
              currentBuild.upstreamBuilds?.each { b ->
                println "CopyArtifacts from ${b.getFullProjectName()}"
                copyArtifacts filter: 'bindings/Zeugwerk_Quickstart/Classes.cs,bindings/Zeugwerk_Quickstart/Enums.cs,bindings/Zeugwerk_Quickstart/Structs.cs', projectName: b.getFullProjectName() as String, selector: upstream(), target: '.', flatten: true, optional: false
              }
              println "Started by a kit: this build is not a release"
            } else {
              def line = releaseLine(env.CHANGE_TARGET ?: env.BRANCH_NAME)
              if (line) {
                env.QUICKSTART_VERSION = newest_public_release(repository: 'https://github.com/Zeugwerk/Tutorial-Quickstart.git', line: line,
                                                               folder: env.QUICKSTART_FOLDER, file: "${env.QUICKSTART_FOLDER} {version}.zip") ?: ''
              }
              if (env.QUICKSTART_VERSION) {
                def zipName = "${env.QUICKSTART_FOLDER} ${env.QUICKSTART_VERSION}.zip"
                dir("${env.WORKSPACE}/quickstart-release") {
                  deleteDir()
                  download_public_file folder: env.QUICKSTART_FOLDER, file: zipName
                  unzip zipFile: zipName, glob: 'bindings/Zeugwerk_Quickstart/*.cs', dir: 'extracted', quiet: true
                }
                ['Classes.cs', 'Enums.cs', 'Structs.cs'].each { file ->
                  bat "copy /Y \"${env.WORKSPACE}\\quickstart-release\\extracted\\bindings\\Zeugwerk_Quickstart\\${file}\" \"${file}\""
                }
                println "Bindings of Quickstart ${env.QUICKSTART_VERSION}"
                env.RELEASE = isNewRelease(line).toString()
              } else {
                println "No Quickstart release for this branch: the committed bindings are used, and this build is not a release"
              }
            }
          }

          // write build information
          def references = [:]
          references.revision = env.COMMIT
          writeJSON file: 'references.json', json: references, pretty: 2
          archiveArtifacts artifacts: "references.json"
        }
      }
    }

    stage('Build') {
      steps {
        script {
          bat "nuget.exe restore"
          dir('bin') { deleteDir() }
          bat "mkdir bin"

          def ret = bat returnStdout: true, script: "Godot.exe --no-window --export \"Windows Desktop\" \"${WORKSPACE}\\bin\\Tutorial_Quickstart_Visualization.exe\""
          println ret
          if(ret.contains("System.Exception: Failed to build project")) {
            error "GODOT project had build errors!"
          }

          dir('bin') {
            archiveArtifacts artifacts: 'Tutorial_Quickstart_Visualization.exe,Tutorial_Quickstart_Visualization.pck,data_Visualization/**/*'
          }

          if (env.RELEASE == 'true') {
            // Uploaded here; the tag comes last.
            def releaseName = "${env.RELEASE_FOLDER} ${env.version}"
            zip zipFile: "${releaseName}.zip", dir: 'bin'
            writeJSON file: "${releaseName}.json", json: [version: env.version, revision: env.COMMIT, versions: ['Tutorial-Quickstart': env.QUICKSTART_VERSION]], pretty: 4
            archiveArtifacts artifacts: "${releaseName}.zip,${releaseName}.json"
            upload_public_download folder: env.RELEASE_FOLDER, file: "${releaseName}.zip"
            upload_public_download folder: env.RELEASE_FOLDER, file: "${releaseName}.json"
          }
        }
      }
    }
  }

  post {
    success {
      script {
        if (env.RELEASE == 'true') {
          tag_version()
        } else {
          println "Not a release: ${env.version} is not tagged"
        }
      }
    }
  }
}

// Whether this build is a new release: its commit or the Quickstart release it is built on differs from
// the newest Visualization release of the line on the download server.
def isNewRelease(String line) {
  if (env.CHANGE_TARGET) {
    println "A pull request build is not a release"
    return false
  }
  def newest = newest_public_release(repository: env.REPOSITORY, line: line, folder: env.RELEASE_FOLDER, file: "${env.RELEASE_FOLDER} {version}.json")
  if (!newest) {
    println "${env.RELEASE_FOLDER} has no release of ${line} yet: this build is the first"
    return true
  }
  def released
  dir("${env.WORKSPACE}/newest-release") {
    deleteDir()
    download_public_file folder: env.RELEASE_FOLDER, file: "${env.RELEASE_FOLDER} ${newest}.json"
    released = readJSON file: "${env.RELEASE_FOLDER} ${newest}.json"
  }
  def releasedQuickstart = released.versions ? released.versions['Tutorial-Quickstart'] : null
  if (released.revision == env.COMMIT && releasedQuickstart == env.QUICKSTART_VERSION) {
    println "${env.RELEASE_FOLDER} ${newest} has commit ${env.COMMIT} and Quickstart ${env.QUICKSTART_VERSION} already: no new release"
    return false
  }
  println "${env.RELEASE_FOLDER} ${newest} has commit ${released.revision} and Quickstart ${releasedQuickstart}; this build releases commit ${env.COMMIT} with Quickstart ${env.QUICKSTART_VERSION}"
  return true
}

// "1.8" for "release/1.8", otherwise null.
@NonCPS
def releaseLine(String branch) {
  def match = (branch ?: '') =~ /^release\/(\d+\.\d+)$/
  return match.matches() ? match.group(1) : null
}
