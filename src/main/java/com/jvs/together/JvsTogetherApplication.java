package com.jvs.together;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class JvsTogetherApplication {
    public static void main(String[] args) { SpringApplication.run(JvsTogetherApplication.class, args); }
}
