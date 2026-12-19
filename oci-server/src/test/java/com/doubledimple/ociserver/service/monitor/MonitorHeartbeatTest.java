package com.doubledimple.ociserver.service.monitor;

import com.doubledimple.dao.entity.InstanceDetails;
import com.doubledimple.dao.repository.OracleInstanceDetailRepository;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;

import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;

class MonitorHeartbeatTest {
    @Test
    void pingSavingAnOlderSnapshotCannotOverwriteTheLatestHeartbeat() {
        Configuration config = new Configuration().addAnnotatedClass(InstanceDetails.class)
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:monitor_heartbeat")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop");
        try (SessionFactory factory = config.buildSessionFactory(); Session session = factory.openSession()) {
            OracleInstanceDetailRepository repo = new JpaRepositoryFactory(session)
                    .getRepository(OracleInstanceDetailRepository.class);
            session.beginTransaction();
            InstanceDetails vm = new InstanceDetails();
            vm.setInstanceId("vm-1");
            vm.setMonitorInstalled(true);
            session.persist(vm);
            InstanceDetails other = new InstanceDetails();
            other.setInstanceId("vm-1");
            other.setMonitorInstalled(true);
            session.persist(other);
            session.getTransaction().commit();

            session.beginTransaction();
            assertEquals("vm-1", repo.findMonitorInstanceId(vm.getId()));
            // 模拟 Ping 读到实体后，心跳任务已经单独更新了数据库。
            Date heartbeat = new Date();
            repo.updateHeartbeat(vm.getId(), heartbeat);
            vm.check(false);
            repo.saveAndFlush(vm);
            session.clear();
            InstanceDetails refreshed = repo.findById(vm.getId()).get();
            assertEquals(0, refreshed.getOnLineEnable().intValue());
            assertEquals(heartbeat, refreshed.getLastHeartbeat());
            assertNull(repo.findById(other.getId()).get().getLastHeartbeat());

            refreshed.setMonitorInstalled(false);
            refreshed.setLastHeartbeat(null);
            repo.saveAndFlush(refreshed);
            repo.updateHeartbeat(vm.getId(), heartbeat);
            session.clear();
            assertNull(repo.findById(vm.getId()).get().getLastHeartbeat());
            session.getTransaction().commit();
        }
    }
}
