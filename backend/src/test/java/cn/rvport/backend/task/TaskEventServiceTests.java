package cn.rvport.backend.task;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class TaskEventServiceTests {
    @Test void sourceEventBroadcastOccursOnlyAfterCommit() {
        var service=new TaskEventService(taskEventRepository,taskSseBroker,taskSseEventBroadcaster);
        var event=contextEvent().withSource(java.util.Map.of("workspaceVersion",2),"Source updated");
        when(taskEventRepository.appendSource(event.projectId(),null,TaskEventType.SOURCE_BASELINE_UPDATED,event.source(),"更新",event.messageEn())).thenReturn(event);
        TransactionSynchronizationManager.initSynchronization();
        service.appendSource(event.projectId(),null,TaskEventType.SOURCE_BASELINE_UPDATED,event.source(),"更新",event.messageEn());
        TransactionSynchronizationManager.getSynchronizations().forEach(sync->sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verify(taskSseBroker,never()).publish(event);verify(taskSseEventBroadcaster,never()).publishTaskEvent(event);
        TransactionSynchronizationManager.clearSynchronization();TransactionSynchronizationManager.initSynchronization();
        service.appendSource(event.projectId(),null,TaskEventType.SOURCE_BASELINE_UPDATED,event.source(),"更新",event.messageEn());
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        verify(taskSseBroker).publish(event);verify(taskSseEventBroadcaster).publishTaskEvent(event);
    }

    @Mock
    private TaskEventRepository taskEventRepository;

    @Mock
    private TaskSseBroker taskSseBroker;

    @Mock
    private TaskSseEventBroadcaster taskSseEventBroadcaster;

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void publishesProgressAfterCommit() {
        var task=cn.rvport.backend.testfixture.TestDataFixtures.task();
        var event=contextEvent();
        when(taskEventRepository.appendProgress(task,"Running")).thenReturn(event);
        TransactionSynchronizationManager.initSynchronization();
        new TaskEventService(taskEventRepository,taskSseBroker,taskSseEventBroadcaster).appendProgress(task,"Running");
        org.mockito.Mockito.verifyNoInteractions(taskSseBroker);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        verify(taskSseBroker).publish(event);
    }

    @Test
    void reconnectBeyondTwentyRetainsSamePercentUpdatesAndLegacyProgress() {
        var service = new TaskEventService(taskEventRepository, taskSseBroker, taskSseEventBroadcaster);
        var project = UUID.randomUUID();
        var task = UUID.randomUUID();
        var events = java.util.stream.LongStream.rangeClosed(101, 130)
                .mapToObj(id -> new TaskEventView(id, "evt_" + id, project, task, "KB_SCAN", "task.progress",
                        TaskStatus.RUNNING, 40, "已处理 " + id, null, null, "kb-scan",
                        TaskEventResource.of("kb_scan_run", task), List.of(), OffsetDateTime.now(), null, "Processed " + id))
                .toList();
        when(taskEventRepository.latestId(project)).thenReturn(130L);
        when(taskEventRepository.listAfter(project, 100, 500)).thenReturn(events);
        org.assertj.core.api.Assertions.assertThat(service.latestEventId(project)).isEqualTo(130L);
        org.assertj.core.api.Assertions.assertThat(service.listAfter(project, 100, 500))
                .hasSize(30).containsExactlyElementsOf(events);
        org.mockito.Mockito.verifyNoInteractions(taskSseBroker, taskSseEventBroadcaster);
        var legacy = events.getFirst().withSource(null, null);
        when(taskEventRepository.append(project, task, TaskEventType.PROGRESS, TaskStatus.RUNNING,
                40, legacy.message(), null, null)).thenReturn(legacy);
        service.append(project, task, TaskEventType.PROGRESS, TaskStatus.RUNNING, 40, legacy.message());
        verify(taskSseBroker).publish(legacy);
        verify(taskSseEventBroadcaster).publishTaskEvent(legacy);
    }

    @Test
    void publishesImmediatelyWhenNoTransactionIsActive() {
        TaskEventService service = new TaskEventService(taskEventRepository, taskSseBroker, taskSseEventBroadcaster);
        TaskEventView event = contextEvent();
        when(taskEventRepository.appendProjectContextChanged(
                event.projectId(),
                event.stageId(),
                event.resource(),
                event.changedFields(),
                event.message()
        )).thenReturn(event);

        service.appendProjectContextChanged(event.projectId(), event.stageId(), event.resource(), event.changedFields(), event.message());

        verify(taskSseBroker).publish(event);
        verify(taskSseEventBroadcaster).publishTaskEvent(event);
    }

    @Test
    void publishesAfterTransactionCommitWhenSynchronizationIsActive() {
        TaskEventService service = new TaskEventService(taskEventRepository, taskSseBroker, taskSseEventBroadcaster);
        TaskEventView event = contextEvent();
        when(taskEventRepository.appendProjectContextChanged(
                event.projectId(),
                event.stageId(),
                event.resource(),
                event.changedFields(),
                event.message()
        )).thenReturn(event);

        TransactionSynchronizationManager.initSynchronization();
        service.appendProjectContextChanged(event.projectId(), event.stageId(), event.resource(), event.changedFields(), event.message());

        verify(taskSseBroker, never()).publish(event);
        verify(taskSseEventBroadcaster, never()).publishTaskEvent(event);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        verify(taskSseBroker).publish(event);
        verify(taskSseEventBroadcaster).publishTaskEvent(event);
    }

    private TaskEventView contextEvent() {
        UUID projectId = UUID.randomUUID();
        UUID resourceId = UUID.randomUUID();
        return new TaskEventView(
                10L,
                "evt_" + UUID.randomUUID(),
                projectId,
                null,
                null,
                TaskEventType.PROJECT_CONTEXT_CHANGED.value(),
                null,
                null,
                "项目上下文已更新",
                null,
                null,
                "context",
                TaskEventResource.of("source_revision", resourceId),
                List.of("activeSourceRevision"),
                OffsetDateTime.now()
        );
    }
}
