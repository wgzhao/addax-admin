package com.wgzhao.addax.admin.scheduler;

import com.wgzhao.addax.admin.model.EtlSource;
import com.wgzhao.addax.admin.redis.MasterElectionService;
import com.wgzhao.addax.admin.repository.EtlSourceRepo;
import com.wgzhao.addax.admin.service.CalendarService;
import com.wgzhao.addax.admin.service.TaskSchedulerService;
import com.wgzhao.addax.admin.service.TaskService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

@Component
@Slf4j
public class CollectionScheduler
    extends MasterOnlySchedulerSupport
{
    private final TaskSchedulerService taskSchedulerService;
    private final EtlSourceRepo etlSourceRepo;
    private final TaskService taskService;
    private final CalendarService calendarService;

    public CollectionScheduler(TaskSchedulerService taskSchedulerService, EtlSourceRepo etlSourceRepo,
        TaskService taskService, MasterElectionService electionService, CalendarService calendarService)
    {
        super(electionService);
        this.taskSchedulerService = taskSchedulerService;
        this.etlSourceRepo = etlSourceRepo;
        this.taskService = taskService;
        this.calendarService = calendarService;
    }

    @Override
    protected String schedulerName()
    {
        return "source cron tasks";
    }

    @Override
    protected void onBecameMaster()
    {
        rescheduleAllTasks();
    }

    @Override
    protected void onLostMaster()
    {
        cancelAllScheduledTasks();
    }

    public void rescheduleAllTasks()
    {
        try {
            List<EtlSource> sources = etlSourceRepo.findByEnabled(true);
            for (EtlSource source : sources) {
                scheduleOrUpdateTask(source);
            }
        }
        catch (Exception e) {
            log.error("Error in rescheduleAllTasks", e);
        }
    }

    public void scheduleOrUpdateTask(EtlSource source)
    {
        // The primary key is the only identity the scheduler can rely on; the source name is not
        // unique either, so using anything else could overwrite another source's cron registration.
        String taskId = "source-" + source.getId();
        if (source.isEnabled() && source.getStartAt() != null) {
            log.info("Scheduling task for source {}({}) at {}", source.getName(), source.getId(),
                source.getStartAt());
            String cronExpression = convertLocalTimeToCron(source.getStartAt());
            taskSchedulerService.cancelTask(taskId);
            // Enqueue is idempotent: DB unique constraint prevents duplicate pending/running entries
            int sourceId = source.getId();
            Runnable task = () -> {
                try {
                    // The cron fires every day; the calendar decides whether this day is one of them.
                    // Cron expressions cannot express "trading days only", and gating here keeps the
                    // registration/reschedule path untouched.
                    //
                    // The calendar is read here rather than taken from the entity captured at registration:
                    // only a schedule change is broadcast to the nodes, so a source whose calendar changed
                    // on its own would otherwise keep collecting on days the calendar excludes until the
                    // master happened to restart.
                    Optional<EtlSource> current = etlSourceRepo.findById(sourceId);
                    if (current.isEmpty()) {
                        log.warn("Source {} is gone, skipping its scheduled collection", sourceId);
                        return;
                    }
                    String calendar = current.get().getCalendar();
                    // Judge the business period the trigger belongs to: before the switch time that is
                    // the previous calendar day, which is also the date the run is booked under.
                    LocalDate businessDate = calendarService.businessPeriodDate();
                    CalendarService.Verdict verdict = calendarService.evaluate(calendar, businessDate);
                    if (!verdict.due()) {
                        calendarService.reportRefusal(verdict, calendar,
                            "source=" + sourceId + ", date=" + businessDate);
                        return;
                    }
                    taskService.executeTasksForSource(sourceId);
                }
                catch (Exception e) {
                    log.error("Error executing scheduled collection for source {}", sourceId, e);
                }
            };
            taskSchedulerService.scheduleTask(taskId, task, cronExpression);
        }
        else {
            taskSchedulerService.cancelTask(taskId);
        }
    }

    public void cancelAllScheduledTasks()
    {
        try {
            taskSchedulerService.cancelAll();
        }
        catch (Exception e) {
            log.error("Error cancelling all scheduled tasks", e);
        }
    }

    public void cancelTask(int sourceId)
    {
        String taskId = "source-" + sourceId;
        taskSchedulerService.cancelTask(taskId);
    }

    private String convertLocalTimeToCron(LocalTime time)
    {
        return String.format("0 %d %d * * ?", time.getMinute(), time.getHour());
    }
}
