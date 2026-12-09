package com.soloproject.backend.support;

import java.util.List;

import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

/**
 * Spring이 실제로 등록한 {@code @Scheduled} 작업을 읽는다 (P6-7d 40P01 개선 A안 검증, 2026-12-08).
 * <p>
 * 어노테이션 문자열이 아니라 {@code ScheduledAnnotationBeanPostProcessor}({@link ScheduledTaskHolder})가 등록한 작업의
 * 간격·첫 실행 지연·마지막 실행 결과를 본다. 작업 식별은 {@code ScheduledMethodRunnable.toString()}(메서드 전체 이름)으로 한다.
 */
public final class ScheduledTaskProbe {

    private ScheduledTaskProbe() {
    }

    /** {@code type.method}로 등록된 fixedDelay 작업 (정확히 하나여야 한다) */
    public static FixedDelayTask fixedDelayTask(ApplicationContext context, Class<?> type, String method) {
        String name = type.getName() + "." + method;
        List<FixedDelayTask> found = context.getBeansOfType(ScheduledTaskHolder.class).values().stream()
                .flatMap(h -> h.getScheduledTasks().stream())
                .map(ScheduledTask::getTask)
                .filter(t -> t instanceof FixedDelayTask && t.getRunnable().toString().equals(name))
                .map(FixedDelayTask.class::cast)
                .toList();
        if (found.size() != 1) {
            throw new AssertionError("scheduled fixedDelay task " + name + " registered " + found.size() + " times");
        }
        return found.getFirst();
    }
}
