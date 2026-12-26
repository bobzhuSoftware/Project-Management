package com.pm;

import com.pm.desktop.TrayInstanceLock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ProjectManagementApplication {
    public static void main(String[] args) {
        boolean tray = false;
        for (String arg : args) {
            if (arg.equals("--pm.tray.enabled=true")) {
                tray = true;
                break;
            }
        }
        // Only one tray instance at a time: a second launch hands off to the running one
        // before Spring (and the DB / process supervisor) ever starts.
        if (tray && !TrayInstanceLock.tryAcquire()) {
            TrayInstanceLock.handOffToRunningInstance();
            System.exit(0);
        }
        SpringApplication app = new SpringApplication(ProjectManagementApplication.class);
        // Tray mode needs AWT; Spring Boot forces headless=true by default.
        if (tray) {
            app.setHeadless(false);
        }
        app.run(args);
    }
}
