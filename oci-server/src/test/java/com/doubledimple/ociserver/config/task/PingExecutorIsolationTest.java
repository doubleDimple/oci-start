package com.doubledimple.ociserver.config.task;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.entity.Tenant;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import com.doubledimple.dao.repository.TenantRepository;
import com.doubledimple.ociserver.config.ThreadPoolConfig;
import com.doubledimple.ociserver.job.AsyncJobRunner;
import com.doubledimple.ociserver.pojo.enums.MessageEnum;
import com.doubledimple.ociserver.service.message.MessageService;
import com.doubledimple.ociserver.service.message.factory.MessageFactory;
import com.doubledimple.ociserver.service.oracle.sync.OciSyncQueueManager;
import com.doubledimple.ociserver.service.oracle.sync.OciSyncService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PingExecutorIsolationTest {

    @Test
    void fiveBusySyncWorkersCannotStarveAFourThreadGeneralPoolOrPing() throws Exception {
        ThreadPoolExecutor general = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(500));
        ThreadPoolExecutor ping = new ThreadPoolConfig().pingExecutor();
        CountDownLatch started = new CountDownLatch(5);
        CountDownLatch release = new CountDownLatch(1);
        OciSyncService sync = mock(OciSyncService.class);
        doAnswer(invocation -> {
            started.countDown();
            release.await();
            return null;
        }).when(sync).processTenantSync(any(Tenant.class));

        OracleInstanceDetailRepository repository = mock(OracleInstanceDetailRepository.class);
        // 空 IP 走本地参数校验，不执行系统命令或访问公网。
        InstanceDetails instance = new InstanceDetails();
        when(repository.findByEnablePingAndCloudType(1, 1)).thenReturn(Collections.singletonList(instance));

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("taskExecutor", ThreadPoolExecutor.class, () -> general, bean -> bean.setPrimary(true));
            context.registerBean("pingExecutor", ThreadPoolExecutor.class, () -> ping);
            context.getBeanFactory().registerSingleton("eventExecutor", (Executor) Runnable::run);
            context.getBeanFactory().registerSingleton("ociSyncService", sync);
            context.getBeanFactory().registerSingleton("oracleInstanceDetailRepository", repository);
            context.getBeanFactory().registerSingleton("tenantRepository", mock(TenantRepository.class));
            context.getBeanFactory().registerSingleton("messageFactory", mock(MessageFactory.class));
            context.register(OciSyncQueueManager.class, PingConnTimeTask.class);
            context.refresh();

            OciSyncQueueManager queue = context.getBean(OciSyncQueueManager.class);
            try {
                assertEquals(6, queue.submitAllTenants(Collections.nCopies(6, new Tenant())));
                assertTrue(started.await(3, TimeUnit.SECONDS));
                assertEquals(1, queue.getQueueDepth());
                assertTrue(general.submit(() -> true).get(2, TimeUnit.SECONDS));

                for (int i = 0; i < 4; i++) {
                    general.submit(() -> { release.await(); return null; });
                }
                CompletableFuture.runAsync(context.getBean(PingConnTimeTask.class)::pingConnTime)
                        .get(3, TimeUnit.SECONDS);
                verify(repository).saveAll(Collections.singletonList(instance));
                assertEquals(0, instance.getOnLineEnable().intValue());
                assertTrue(ping.getTaskCount() > 0);
            } finally {
                release.countDown();
            }
            queue.shutdown();
            verify(sync, times(6)).processTenantSync(any(Tenant.class));
            assertFalse(queue.submitSyncTask(new Tenant()));
            assertFalse(general.isShutdown());
        } finally {
            general.shutdownNow();
            ping.shutdownNow();
        }
    }

    @Test
    void timeoutKeepsFinishedResultsAndReleasesSingleFlightForTheNextRun() throws Exception {
        ExecutorService executor = mock(ExecutorService.class);
        CompletableFuture<Boolean> cancelled = new CompletableFuture<>();
        cancelled.cancel(true);
        List<Future<Boolean>> partial = Arrays.asList(CompletableFuture.completedFuture(true), cancelled);
        List<Future<Boolean>> complete = Collections.nCopies(2, CompletableFuture.completedFuture(true));
        when(executor.<Boolean>invokeAll(any(), eq(4L), eq(TimeUnit.MINUTES)))
                .thenReturn(partial).thenReturn(complete);
        OracleInstanceDetailRepository repository = mock(OracleInstanceDetailRepository.class);
        InstanceDetails first = new InstanceDetails();
        InstanceDetails second = new InstanceDetails();
        List<InstanceDetails> instances = Arrays.asList(first, second);
        when(repository.findByEnablePingAndCloudType(1, 1)).thenReturn(instances);
        when(repository.findByCloudType(1)).thenReturn(instances);
        PingConnTimeTask task = new PingConnTimeTask();
        ReflectionTestUtils.setField(task, "oracleInstanceDetailRepository", repository);
        ReflectionTestUtils.setField(task, "pingExecutor", executor);

        AsyncJobRunner jobs = new AsyncJobRunner();
        jobs.runOnce("ping-conn-time", task::pingConnTime);
        verify(repository).saveAll(Collections.singletonList(first));
        assertEquals(1, second.getOnLineEnable().intValue());
        jobs.runOnce("ping-conn-time", task::pingConnTime);
        verify(repository).saveAll(instances);
        assertTrue(task.batchPing());
        verify(repository).findByCloudType(1);
    }

    @Test
    void slowNotificationCannotDelaySavingPingResults() throws Exception {
        CountDownLatch sending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MessageService channel = mock(MessageService.class);
        doAnswer(invocation -> {
            sending.countDown();
            release.await();
            return null;
        }).when(channel).sendMessageTemplate(anyString());
        MessageFactory factory = mock(MessageFactory.class);
        when(factory.getType(MessageEnum.TELEGRAM)).thenReturn(channel);
        Tenant tenant = new Tenant();
        tenant.setRegion("us-phoenix-1");
        TenantRepository tenants = mock(TenantRepository.class);
        when(tenants.findById(1L)).thenReturn(Optional.of(tenant));
        InstanceDetails instance = new InstanceDetails();
        instance.setTenantId(1L);
        OracleInstanceDetailRepository repository = mock(OracleInstanceDetailRepository.class);
        when(repository.findByCloudType(1)).thenReturn(Collections.singletonList(instance));

        ThreadPoolTaskExecutor events = new ThreadPoolConfig().eventExecutor();
        ThreadPoolExecutor ping = new ThreadPoolConfig().pingExecutor();
        try {
            PingConnTimeTask task = new PingConnTimeTask();
            ReflectionTestUtils.setField(task, "oracleInstanceDetailRepository", repository);
            ReflectionTestUtils.setField(task, "tenantRepository", tenants);
            ReflectionTestUtils.setField(task, "messageFactory", factory);
            ReflectionTestUtils.setField(task, "eventExecutor", events);
            ReflectionTestUtils.setField(task, "pingExecutor", ping);
            CompletableFuture<Boolean> finished = CompletableFuture.supplyAsync(task::batchPing);
            assertTrue(sending.await(3, TimeUnit.SECONDS));
            assertTrue(finished.get(2, TimeUnit.SECONDS));
            verify(repository).saveAll(Collections.singletonList(instance));
            assertEquals(1, instance.getOfflineNotify().intValue());
        } finally {
            release.countDown();
            events.shutdown();
            ping.shutdownNow();
        }
    }
}
