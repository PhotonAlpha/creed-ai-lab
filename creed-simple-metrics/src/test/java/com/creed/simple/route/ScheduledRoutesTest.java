package com.creed.simple.route;

import com.creed.simple.audit.AuditEventSync;
import org.apache.camel.CamelContext;
import org.apache.camel.cluster.CamelClusterService;
import org.apache.camel.component.file.cluster.FileLockClusterService;
import org.apache.camel.component.quartz.QuartzComponent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.quartz.CronTrigger;
import org.quartz.TriggerKey;
import org.springframework.context.support.GenericXmlApplicationContext;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The real {@code camel/scheduled-routes.xml} on a one-second cron, leader by file lock, the job stubbed. */
class ScheduledRoutesTest {

    @Test
    void theCronKeepsFiringAfterAFailedRunAndNeverOverlaps(@TempDir Path locks) throws Exception {
        CountDownLatch runs = new CountDownLatch(3);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger mostAtOnce = new AtomicInteger();
        AuditEventSync job = new AuditEventSync(null, null) {
            @Override
            public int run() {
                mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
                try {
                    Thread.sleep(1300); // longer than the cron's second
                    runs.countDown();
                    if (runs.getCount() == 2) {
                        throw new IllegalStateException("downstream away");
                    }
                    return 1;
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                } finally {
                    running.decrementAndGet();
                }
            }
        };
        FileLockClusterService cluster = new FileLockClusterService();
        cluster.setRoot(locks.toString());
        cluster.setAcquireLockDelay(100, TimeUnit.MILLISECONDS);
        cluster.setAcquireLockInterval(1, TimeUnit.SECONDS);

        try (GenericXmlApplicationContext context = new GenericXmlApplicationContext()) {
            context.registerBean("auditEventSync", AuditEventSync.class, () -> job);
            context.registerBean("cluster", CamelClusterService.class, () -> cluster);
            context.load("classpath:scheduled-routes-test.xml");
            context.refresh();

            assertThat(runs.await(20, TimeUnit.SECONDS)).as("three runs, the first one failed").isTrue();
            assertThat(mostAtOnce).as("stateful=true").hasValue(1);
            CronTrigger trigger = (CronTrigger) context.getBean(CamelContext.class)
                    .getComponent("quartz", QuartzComponent.class).getScheduler()
                    .getTrigger(TriggerKey.triggerKey("audit-sync", "scheduled"));
            assertThat(trigger.getCronExpression()).isEqualTo("0/1 * * * * ?");
            assertThat(trigger.getTimeZone().getID()).isEqualTo("Asia/Shanghai");
            assertThat(trigger.getMisfireInstruction()).isEqualTo(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING);
        }
    }
}
