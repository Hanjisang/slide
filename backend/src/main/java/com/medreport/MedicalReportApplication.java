package com.medreport;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class MedicalReportApplication {
    public static void main(String[] args) {
        var context = SpringApplication.run(MedicalReportApplication.class, args);
        if (context.getEnvironment().containsProperty("migrate-storage-target")) {
            System.exit(SpringApplication.exit(context));
        }
    }
}

