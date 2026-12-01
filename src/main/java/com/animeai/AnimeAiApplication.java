package com.animeai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** anime-ai：番剧 AI 对话（SSE + 工具调用）与 RAG 检索服务。 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AnimeAiApplication {

    public static void main(String[] args) {
        SpringApplication.run(AnimeAiApplication.class, args);
    }
}
