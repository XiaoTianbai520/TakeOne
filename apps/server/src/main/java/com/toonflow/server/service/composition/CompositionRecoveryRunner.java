package com.toonflow.server.service.composition;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * #38 启动恢复：应用就绪前把上次进程退出时遗留的 queued/running 合成作业标记为失败（INTERRUPTED），
 * 并清理其临时工作目录与暂存对象，避免新实例把不完整成片当成可交付结果。
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
public class CompositionRecoveryRunner implements ApplicationRunner {
    private final CompositionService compositionService;

    public CompositionRecoveryRunner(CompositionService compositionService) {
        this.compositionService = compositionService;
    }

    @Override
    public void run(ApplicationArguments args) {
        compositionService.recoverOnStartup();
    }
}
