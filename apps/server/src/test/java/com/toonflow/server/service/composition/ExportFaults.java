package com.toonflow.server.service.composition;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetMediaProbe;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** 只在本次导出的外部边界注入故障。对象 PUT 和数据库提交仍由隔离服务实际完成。 */
public final class ExportFaults implements AutoCloseable {
    public interface Beans {
        <T> T get(Class<T> type);
    }

    public enum Failure { PUT_AND_FIRST_DELETE, COMMIT_RECEIPT }

    public final CompositionService worker;
    public final List<String> written = new ArrayList<>();
    public boolean lostReceipt;
    public boolean failedDelete;
    private final CountDownLatch finished = new CountDownLatch(1);

    public ExportFaults(Beans beans, Failure failure) {
        var real = beans.get(ObjectStorage.class);
        var tx = beans.get(PlatformTransactionManager.class);
        var storage = (ObjectStorage) Proxy.newProxyInstance(ObjectStorage.class.getClassLoader(),
                new Class<?>[]{ObjectStorage.class}, (proxy, method, args) -> {
                    var name = method.getName();
                    if ("delete".equals(name) && failure == Failure.PUT_AND_FIRST_DELETE
                            && !failedDelete && written.contains(args[0])) {
                        failedDelete = true;
                        throw new IllegalStateException("首次删除失败");
                    }
                    var result = invoke(real, method, args);
                    if ("put".equals(name) || "putBytes".equals(name)) {
                        written.add((String) args[0]);
                        if (failure == Failure.PUT_AND_FIRST_DELETE) {
                            lostReceipt = true;
                            throw new IllegalStateException("对象已写入，回执丢失");
                        }
                    }
                    if ("deletePrefix".equals(name)) finished.countDown();
                    return result;
                });
        var transactions = (PlatformTransactionManager) Proxy.newProxyInstance(tx.getClass().getClassLoader(),
                new Class<?>[]{PlatformTransactionManager.class}, (proxy, method, args) -> {
                    var result = invoke(tx, method, args);
                    if ("commit".equals(method.getName()) && failure == Failure.COMMIT_RECEIPT
                            && written.size() == 3 && !lostReceipt) {
                        lostReceipt = true;
                        throw new IllegalStateException("成片已提交，回执丢失");
                    }
                    return result;
                });
        var guard = new CompositionInputGuard(beans.get(NamedParameterJdbcTemplate.class), storage, tx);
        worker = new CompositionService(beans.get(CompositionProperties.class), beans.get(CompositionRepository.class),
                beans.get(CompositionMediaTools.class), beans.get(FfmpegExecuteService.class),
                beans.get(AssetLibraryService.class), beans.get(ProjectAccessService.class), storage,
                beans.get(ObjectMapper.class), transactions, guard, beans.get(AssistantAssetSearch.class),
                beans.get(CompositionCanvas.class), beans.get(AssetMediaProbe.class));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    public void await() throws InterruptedException {
        if (!finished.await(60, TimeUnit.SECONDS)) throw new AssertionError("合成未结束");
    }

    @Override
    public void close() {
        worker.shutdown();
    }
}
