// TakeOne 内网发布流水线：main 提交 -> 发布闸门 + 全量验证 -> 宿主前后端分离部署。
// 发布闸门要求 GitHub Actions 的 main 推送检查成功，且远端 main 仍指向同一提交。
// 迁移指纹变化时部署脚本会停下等待人工确认（参数 CONFIRM_MIGRATIONS）。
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

    parameters {
        booleanParam(
            name: 'CONFIRM_MIGRATIONS',
            defaultValue: false,
            description: '仅在发布包含新 Flyway 迁移（或首次建立基线）时勾选：确认允许备份并执行迁移。'
        )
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

        stage('Deploy on host') {
            steps {
                withEnv(["TAKEONE_MIGRATIONS_CONFIRMED=${params.CONFIRM_MIGRATIONS ? 'true' : 'false'}"]) {
                    sh '''#!/usr/bin/env bash
                        set -euo pipefail
                        docker run --rm --privileged --pid=host --network host --user 0 \
                            -e TAKEONE_MIGRATIONS_CONFIRMED \
                            --entrypoint /usr/bin/nsenter myubuntu/jenkins:lts-jdk21-docker \
                            -t 1 -m -u -i -n -p -- \
                            /bin/bash /opt/apps/takeone-ci/workspace/deploy/deploy.sh "$RELEASE_SHA" /opt/apps/takeone-ci/workspace
                    '''
                }
            }
        }
    }

    post {
        always {
            archiveArtifacts(
                artifacts: 'output/**,apps/server/target/surefire-reports/**',
                allowEmptyArchive: true,
                fingerprint: false
            )
        }
        success {
            echo "TakeOne ${env.RELEASE_SHA} 已通过发布闸门并完成宿主部署：http://192.168.1.102"
        }
        failure {
            echo "TakeOne ${env.RELEASE_SHA} 流水线失败；若已进入部署阶段，deploy.sh 已尝试自动回滚，请查看日志确认。"
        }
    }
}
