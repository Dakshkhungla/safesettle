package dev.daksh.safesettle;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class SafesettleApplication {
    public static void main(String[] args) {
        SpringApplication.run(SafesettleApplication.class, args);
    }
}
