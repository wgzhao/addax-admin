package com.wgzhao.addax.admin;

import com.wgzhao.addax.admin.cli.PasswordResetCli;
import com.wgzhao.addax.admin.cli.RotateSecretsCli;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

// The MongoDB driver is a source-adapter dependency only and no Spring Data MongoDB starter is
// present, so Boot never creates an auto-configured client for localhost:27017.
@SpringBootApplication
@EnableAsync
@EnableScheduling
public class AdminApplication
{
    public static void main(String[] args)
    {
        // Intercept break-glass CLI commands before booting Spring so password recovery does not
        // bind HTTP ports, run Flyway, connect to Redis, or start schedulers.
        if (PasswordResetCli.isResetPasswordCommand(args)) {
            System.exit(PasswordResetCli.run(args));
        }
        if (RotateSecretsCli.isRotateSecretsCommand(args)) {
            System.exit(RotateSecretsCli.run(args));
        }
        // 柜台交易日历的服务器只下发叶子证书、不带中间 CA，JVM 默认不会按 AIA 扩展去补（curl 会），
        // 握手就会失败在 PKIX path building。这个开关让 JDK 自动补齐中间证书，不放松任何校验；
        // 必须尽早设置：证书链构建相关的静态状态一旦初始化就不会再读它。
        System.setProperty("com.sun.security.enableAIAcaIssuers", "true");
        SpringApplication.run(AdminApplication.class, args);
    }
}
