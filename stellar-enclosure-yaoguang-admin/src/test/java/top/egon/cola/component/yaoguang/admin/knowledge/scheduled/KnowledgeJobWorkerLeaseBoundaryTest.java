package top.egon.cola.component.yaoguang.admin.knowledge.scheduled;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import top.egon.cola.component.common.id.autoconfigure.IdGeneratorAutoConfiguration;
import top.egon.cola.component.yaoguang.admin.config.GatewayPersistenceContextComponent;
import top.egon.cola.component.yaoguang.admin.config.properties.KnowledgeProperties;
import top.egon.cola.component.yaoguang.admin.knowledge.service.KnowledgeJobService;

import java.util.Map;
import java.util.concurrent.Callable;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KnowledgeJobWorkerLeaseBoundaryTest {
    private final KnowledgeJobService jobs = mock(KnowledgeJobService.class);
    private final GatewayPersistenceContextComponent persistence = mock(GatewayPersistenceContextComponent.class);

    @Test
    void managedWorkerStopsClaimingWhenItsActualLeaseIsLost() throws Exception {
        var authority = mock(IdGeneratorAutoConfiguration.class);
        try (var context = workerContext(true, authority)) {
            var worker = context.getBean(KnowledgeJobWorker.class);
            worker.poll();
            verify(jobs).claimAvailable(1);

            doThrow(new IllegalStateException("lease fenced")).when(authority).assertRedisLeaseAvailable();
            worker.poll();
            verify(jobs, times(1)).claimAvailable(1);
            verify(persistence, times(1)).call(isNull(), any());
        }
    }

    @Test
    void managedWorkerRefusesClaimsWithoutTheAuthorityBean() throws Exception {
        try (var context = workerContext(true, null)) {
            context.getBean(KnowledgeJobWorker.class).poll();
            verifyNoInteractions(persistence, jobs);
        }
    }

    @Test
    void existingExplicitLocalModeKeepsItsClaimPath() throws Exception {
        try (var context = workerContext(false, null)) {
            context.getBean(KnowledgeJobWorker.class).poll();
            verify(jobs).claimAvailable(1);
        }
    }

    private AnnotationConfigApplicationContext workerContext(boolean managed, IdGeneratorAutoConfiguration authority)
            throws Exception {
        var executor = mock(ThreadPoolTaskExecutor.class);
        when(executor.getMaxPoolSize()).thenReturn(1);
        when(persistence.call(isNull(), any())).thenAnswer(invocation -> invocation.getArgument(1, Callable.class).call());

        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("worker-test", Map.of(
                "yaoguang.knowledge.enabled", "true", "yaoguang.knowledge.worker-enabled", "true",
                "egon.cola.component.id.redis.require-lease", Boolean.toString(managed))));
        context.registerBean("knowledgeJobServiceImpl", KnowledgeJobService.class, () -> jobs);
        context.registerBean("knowledgeJobStrategyRegistry", Map.class, () -> Map.of());
        context.registerBean("knowledgeJobTaskExecutor", ThreadPoolTaskExecutor.class, () -> executor);
        context.registerBean("gatewayPersistenceContextComponent", GatewayPersistenceContextComponent.class, () -> persistence);
        context.registerBean(KnowledgeProperties.BEAN_NAME, KnowledgeProperties.class, KnowledgeProperties::new);
        if (authority != null) {
            context.registerBean(IdGeneratorAutoConfiguration.class.getName(), IdGeneratorAutoConfiguration.class, () -> authority);
        }
        context.register(KnowledgeJobWorker.class);
        context.refresh();
        return context;
    }
}
