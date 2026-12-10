package devPilot.backend.config;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import devPilot.backend.services.ai.BatchedGeminiEmbeddingModel;

@Configuration
public class EmbeddingConfig {

    @Bean
    EmbeddingModel embeddingModel(
            @Value("${spring.ai.google.genai.api-key}") String apiKey,
            @Value("${app.embedding.model:gemini-embedding-001}") String model,
            @Value("${app.embedding.dimensions:1536}") int dimensions,
            @Value("${app.embedding.retries:3}") int retries) {
        return new BatchedGeminiEmbeddingModel(apiKey, model, dimensions, retries);
    }
}
