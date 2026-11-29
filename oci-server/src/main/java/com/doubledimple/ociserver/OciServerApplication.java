package com.doubledimple.ociserver;

import com.doubledimple.ociserver.vault.VaultRuntimeCoordinator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = {SecurityAutoConfiguration.class})
@EnableScheduling
@EnableAsync
@Slf4j
@ComponentScan(basePackages = {
        "com.doubledimple.ociserver",
        "com.doubledimple.dao",
        "com.doubledimple.ociai",
        "com.doubledimple.ocimonitor"
})
@EnableJpaRepositories(basePackages = {
        "com.doubledimple.dao.repository"
})
@EntityScan(basePackages = {
        "com.doubledimple.dao.entity"
})
@EnableRetry
public class OciServerApplication {

    public static void main(String[] args) {
        VaultRuntimeCoordinator.run(args);
    }
}
