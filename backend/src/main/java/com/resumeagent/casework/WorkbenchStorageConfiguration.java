package com.resumeagent.casework;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

@Configuration(proxyBeanMethods = false)
class WorkbenchStorageConfiguration {

    @Bean
    DataSource workbenchDataSource(@Value("${resume-agent.data-directory}") Path dataDirectory)
            throws IOException {
        Path appDirectory = Files.createDirectories(dataDirectory.toAbsolutePath().resolve("app"));
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(5000);
        SQLiteDataSource dataSource = new SQLiteDataSource(config);
        dataSource.setUrl("jdbc:sqlite:" + appDirectory.resolve("workbench.db"));
        return dataSource;
    }
}
