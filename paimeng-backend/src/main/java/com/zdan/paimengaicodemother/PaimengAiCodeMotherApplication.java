package com.zdan.paimengaicodemother;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import java.util.Arrays;
import java.util.Map;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.MapPropertySource;

/**
 * 派蒙零代码应用生成后端入口
 *
 * @author LXH
 */
@EnableCaching
@EnableConfigurationProperties(WorkspaceProperties.class)
@SpringBootApplication
@MapperScan("com.zdan.paimengaicodemother.mapper")
public class PaimengAiCodeMotherApplication {

    public static void main(String[] args) {
        var app = new SpringApplication(PaimengAiCodeMotherApplication.class);
        if (Arrays.asList(args).contains("--paimeng.source.recovery.operator-mode=true")) {
            app.addListeners((ApplicationListener<ApplicationEnvironmentPreparedEvent>) event ->
                    event.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                            "sourceRecoveryCommand", Map.of("spring.main.web-application-type", "none"))));
            app.run(args).close();
        } else {
            app.run(args);
        }
    }
}
