package com.englishapp.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class EnglishAppServer {
    public static void main(String[] args) {
        SpringApplication.run(EnglishAppServer.class, args);
    }
}
