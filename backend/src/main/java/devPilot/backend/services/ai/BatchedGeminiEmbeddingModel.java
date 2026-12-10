package devPilot.backend.services.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.AbstractEmbeddingModel;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import com.google.genai.Client;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.EmbedContentConfig;
import com.google.genai.types.EmbedContentResponse;

import lombok.extern.slf4j.Slf4j;

/**
 * Gemini embedding model that uses the batch endpoint (up to 100 texts per HTTP request)
 * instead of Spring AI's default one-request-per-text client.
 */
@Slf4j
public class BatchedGeminiEmbeddingModel extends AbstractEmbeddingModel {

    private static final int MAX_BATCH_SIZE = 100;
    private static final Pattern RETRY_DELAY = Pattern.compile("\"retryDelay\"\\s*:\\s*\"(\\d+)s\"");

    private final Client client;
    private final String model;
    private final int dimensions;
    private final int retries;

    public BatchedGeminiEmbeddingModel(String apiKey, String model, int dimensions, int retries) {
        this.client = Client.builder().apiKey(apiKey).build();
        this.model = model;
        this.dimensions = dimensions;
        this.retries = Math.max(1, retries);
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<String> inputs = request.getInstructions();
        List<Embedding> embeddings = new ArrayList<>(inputs.size());

        for (int start = 0; start < inputs.size(); start += MAX_BATCH_SIZE) {
            List<String> batch = inputs.subList(start, Math.min(start + MAX_BATCH_SIZE, inputs.size()));
            List<float[]> vectors = embedBatch(batch);
            for (int i = 0; i < vectors.size(); i++) {
                embeddings.add(new Embedding(vectors.get(i), start + i));
            }
        }

        return new EmbeddingResponse(embeddings);
    }

    @Override
    public float[] embed(Document document) {
        return embed(document.getText());
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    private List<float[]> embedBatch(List<String> texts) {
        int attempt = 0;
        while (true) {
            try {
                EmbedContentResponse response = client.models.embedContent(
                        model,
                        texts,
                        EmbedContentConfig.builder()
                                .outputDimensionality(dimensions)
                                .build());

                List<ContentEmbedding> embeddings = response.embeddings()
                        .orElseThrow(() -> new IllegalStateException("Gemini returned no embeddings"));
                return embeddings.stream().map(this::toVector).toList();
            } catch (RuntimeException ex) {
                attempt++;
                if (attempt >= retries || !isRetryable(ex)) {
                    throw ex;
                }
                long delay = retryDelayMs(ex, attempt);
                log.warn("Embedding request failed ({}). Retry {}/{} in {} ms",
                        ex.getMessage(), attempt, retries, delay);
                sleep(delay);
            }
        }
    }

    private float[] toVector(ContentEmbedding embedding) {
        List<Float> values = embedding.values()
                .orElseThrow(() -> new IllegalStateException("Gemini returned an embedding without values"));
        float[] vector = new float[values.size()];
        for (int i = 0; i < values.size(); i++) {
            vector[i] = values.get(i);
        }
        return vector;
    }

    private static boolean isRetryable(Throwable ex) {
        String message = String.valueOf(ex.getMessage()).toLowerCase();
        if (message.contains("credit") || message.contains("api key") || message.contains("unauthorized")) {
            return false;
        }
        return message.contains("429") || message.contains("quota")
                || message.contains("rate limit") || message.contains("timeout")
                || message.contains("502") || message.contains("503") || message.contains("504");
    }

    private static long retryDelayMs(Throwable ex, int attempt) {
        Matcher matcher = RETRY_DELAY.matcher(String.valueOf(ex.getMessage()));
        if (matcher.find()) {
            return Math.min(60_000L, Long.parseLong(matcher.group(1)) * 1000L + 500L);
        }
        return Math.min(30_000L, 1000L * (1L << Math.min(attempt, 5)));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while backing off", ex);
        }
    }
}
