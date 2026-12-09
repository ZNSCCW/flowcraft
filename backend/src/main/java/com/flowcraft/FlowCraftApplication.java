package com.flowcraft;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@MapperScan("com.flowcraft.module.**.mapper")
@ConfigurationPropertiesScan("com.flowcraft.config")
public class FlowCraftApplication {

    public static void main(String[] args) {
        SpringApplication.run(FlowCraftApplication.class, args);
    }
}
