// TakeOne 内网发布流水线：main 提交 -> 发布闸门 + 全量验证 -> 宿主前后端分离部署。
// 发布闸门要求 GitHub Actions 的 main 推送检查成功，且远端 main 仍指向同一提交。
// 迁移指纹变化时等待人工确认本次提交和新旧指纹。
pipeline {
    agent {
        node {
            label 'built-in'
            customWorkspace '/opt/apps/takeone-ci/workspace'
        }
    }

    environment {
        RELEASE_WORKSPACE = '/opt/apps/takeone-ci/workspace'
    }

    options {
        timestamps()
        disableConcurrentBuilds()
        timeout(time: 90, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '20'))
    }

    stages {
        stage('Checkout main') {
            steps {
                script {
                    checkout scm
                    env.RELEASE_SHA = sh(
                        script: 'git -C /opt/apps/takeone-ci/workspace rev-parse HEAD',
                        returnStdout: true
                    ).trim()
                    currentBuild.displayName = "#${env.BUILD_NUMBER} ${env.RELEASE_SHA.take(12)}"
                    echo "Release SHA: ${env.RELEASE_SHA}"
                }
            }
        }

        stage('Build CI toolchain image') {
            steps {
                sh '''#!/usr/bin/env bash
                    set -euo pipefail
                    docker build --network host -f "$RELEASE_WORKSPACE/deploy/ci/Dockerfile" \
                        -t "takeone-ci:$RELEASE_SHA" "$RELEASE_WORKSPACE"
                '''
            }
        }

        stage('Release gate, build and full verification') {
            steps {
                sh '''#!/usr/bin/env bash
                    set -euo pipefail
                    mkdir -p /opt/apps/takeone-ci/m2 /opt/apps/takeone-ci/bun-cache
                    docker run --rm --init --network host --user 0 --shm-size=1g \
                        --mount type=bind,src=/opt/apps/takeone-ci/workspace,dst=/workspace \
                        --mount type=bind,src=/opt/apps/takeone-ci/m2,dst=/root/.m2 \
                        --mount type=bind,src=/opt/apps/takeone-ci/bun-cache,dst=/root/.bun/install/cache \
                        --env-file /opt/apps/takeone-ci/ci.env \
                        -w /workspace \
                        -e CI=true \
                        -e RELEASE_SHA="$RELEASE_SHA" \
                        -e GIT_CONFIG_COUNT=1 \
                        -e GIT_CONFIG_KEY_0=safe.directory \
                        -e GIT_CONFIG_VALUE_0=/workspace \
                        "takeone-ci:$RELEASE_SHA" \
                        bun run release:check "$RELEASE_SHA"
                '''
            }
        }

        stage('Migration approval') {
            steps {
                script {
                    def plan = sh(returnStdout: true, script: '''#!/usr/bin/env bash
                        set -euo pipefail
                        docker run --rm --privileged --pid=host --network host --user 0 \
                            --entrypoint /usr/bin/nsenter myubuntu/jenkins:lts-jdk21-docker \
                            -t 1 -m -u -i -n -p -- \
                            /bin/bash /opt/apps/takeone-ci/workspace/deploy/migrationPlan.sh "$RELEASE_WORKSPACE/apps/server/src/main/resources/db/migration" /opt/apps/takeone/currentMigrationsHash "$RELEASE_WORKSPACE"
                    ''').trim()
                    env.APPROVAL = 'unchanged'
                    if (plan != 'unchanged') {
                        if (!(plan ==~ /(none|[a-f0-9]{64}):[a-f0-9]{64}/)) {
                            error('无法确认迁移指纹')
                        }
                        timeout(time: 20, unit: 'MINUTES') {
                            input message: "确认已核对存量兼容、对象备份与回退方案，允许备份数据库并切换 SQL 或业务格式？提交 ${env.RELEASE_SHA}，旧指纹:新指纹 ${plan}", ok: '确认备份和迁移'
                        }
                        sh '''#!/usr/bin/env bash
                            set -eu
                            docker run --rm --network host -v "$RELEASE_WORKSPACE:/workspace:ro" -w /workspace \
                                -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0=/workspace \
                                "takeone-ci:$RELEASE_SHA" bun scripts/releaseGate.mjs "$RELEASE_SHA" --recheck
                        '''
                        env.APPROVAL = "${env.RELEASE_SHA}:${plan}"
                    }
                }
            }
        }

        stage('Deploy on host') {
            steps {
                sh '''#!/usr/bin/env bash
                        set -euo pipefail
                        docker run --rm --privileged --pid=host --network host --user 0 \
                            --entrypoint /usr/bin/nsenter myubuntu/jenkins:lts-jdk21-docker \
                            -t 1 -m -u -i -n -p -- \
                            /bin/bash /opt/apps/takeone-ci/workspace/deploy/deploy.sh "$RELEASE_SHA" "$RELEASE_WORKSPACE" "$APPROVAL"
                    '''
            }
        }
    }

    post {
        always {
            script {
                if (env.RELEASE_SHA && fileExists('deploy/ci/reports.sh')) {
                    def reports = sh(returnStdout: true, script: "bash deploy/ci/reports.sh ${currentBuild.startTimeInMillis}").trim()
                    if (reports) {
                        archiveArtifacts(artifacts: reports, followSymlinks: false, fingerprint: false)
                    }
                }
            }
        }
        success {
            echo "TakeOne ${env.RELEASE_SHA} 已通过发布闸门并完成宿主部署：http://192.168.1.102"
        }
        failure {
            echo "TakeOne ${env.RELEASE_SHA} 流水线失败；若已进入部署阶段，deploy.sh 已尝试自动回滚，请查看日志确认。"
        }
    }
}
