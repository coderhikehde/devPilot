package devPilot.backend.services.indexing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.springframework.stereotype.Service;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.scheduling.annotation.Async;

import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;
import devPilot.backend.exceptions.BadRequestException;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.UserService;
import devPilot.backend.services.ai.RagSettings;
import devPilot.backend.services.github.GitHubRateLimiter;
import devPilot.backend.services.github.GithubApiClient;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class IndexingService {
    private static final int PROGRESS_EVERY_N_FILES = 5;

    private final RepositoryRepository repositoryRepository;
    private final UserService userService;
    private final GithubApiClient gitHubApiClient;
    private final CodeFileFilter fileFilter;
    private final CodeChunker codeChunker;
    private final GitHubRateLimiter rateLimiter;
    private final VectorStore vectorStore;
    private final JdbcTemplate jdbcTemplate;

    @Value("${app.indexing.max-file-bytes:102400}")
    private long maxFileBytes;

    /** How many files are downloaded from GitHub at the same time. */
    @Value("${app.indexing.fetch-concurrency:6}")
    private int fetchConcurrency;

    /** How many embedding batches are sent to the model at the same time. */
    @Value("${app.indexing.embed-concurrency:3}")
    private int embedConcurrency;

    /** Attempts per embedding batch before the whole indexing run fails. */
    @Value("${app.indexing.embed-retries:3}")
    private int embedRetries;

    /** Chunks per embedding batch. Lower it to reduce peak memory. */
    @Value("${app.indexing.vector-batch-size:32}")
    private int vectorBatchSize;

    /** When true, unchanged files are skipped on re-index (matched by Git blob SHA). */
    @Value("${app.indexing.incremental:true}")
    private boolean incremental;

    /** pgvector table used for the metadata queries. */
    @Value("${spring.ai.vectorstore.pgvector.table-name:vector_store}")
    private String vectorTableName;

    public Repository startIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        if (repo.getIndexStatus() == IndexStatus.INDEXING) {
            throw new BadRequestException("Repository is already being indexed");
        }

        repo.setIndexStatus(IndexStatus.INDEXING);
        repo.setFilesProcessed(0);
        repo.setFilesTotal(0);
        repo.setChunkCount(0);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());
        return repositoryRepository.save(repo);
    }

    @Async("indexingExecutor")
     public void indexAsync(UUID repoId, UUID userId) {
        try {
            doIndex(repoId, userId);
        } catch (Exception ex) {
            log.error("Indexing failed for repo {}", repoId, ex);
            markFailed(repoId, ex.getMessage());
        }
    }


    private void doIndex(UUID repoId, UUID userId) throws InterruptedException {
        long startedAt = System.currentTimeMillis();
        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));
        String token = userService.decryptAccessToken(userService.requiredById(userId));

        Map<String, Object> tree = gitHubApiClient.getRepoTree(
                token, repo.getOwner(), repo.getName(), repo.getDefaultBranch());
        List<RepoFile> repoFiles = listIndexableFiles(tree);

        Map<String, String> indexedShas = incremental ? loadIndexedFileShas(repoId) : Map.of();
        if (!incremental) {
            deleteExistingVectors(repoId.toString());
        } else {
            deleteStaleVectors(repoId, repoFiles, indexedShas);
        }

        List<RepoFile> filesToIndex = repoFiles.stream()
                .filter(file -> !file.sha().equals(indexedShas.get(file.path())))
                .toList();

        updateProgress(repoId, filesToIndex.size(), 0, 0, IndexStatus.INDEXING, null);

        ExecutorService fetchPool = Executors.newFixedThreadPool(Math.max(1, fetchConcurrency));
        ExecutorService embedPool = Executors.newFixedThreadPool(Math.max(1, embedConcurrency));
        CompletionService<FetchedFile> fetchedFiles = new ExecutorCompletionService<>(fetchPool);
        List<Future<?>> pendingEmbeds = new ArrayList<>();
        List<Document> batch = new ArrayList<>();
        int processed = 0;
        int totalChunks = 0;

        try {
            int nextFile = 0;
            int inFlight = 0;

            while (nextFile < filesToIndex.size() || inFlight > 0) {
                while (inFlight < fetchConcurrency && nextFile < filesToIndex.size()) {
                    RepoFile file = filesToIndex.get(nextFile++);
                    fetchedFiles.submit(() -> new FetchedFile(
                            file.path(), file.sha(), fetchWithRetry(token, repo, file.path())));
                    inFlight++;
                }

                FetchedFile fetched;
                try {
                    fetched = fetchedFiles.take().get();
                } catch (ExecutionException ex) {
                    log.warn("Skipping file in {}: {}", repo.getFullName(), rootMessage(ex));
                    processed++;
                    continue;
                } finally {
                    inFlight--;
                }

                try {
                    List<Document> chunks = codeChunker.chunkFile(
                            repoId.toString(), fetched.path(), fetched.content(), fetched.sha());
                    batch.addAll(chunks);
                    totalChunks += chunks.size();
                    if (batch.size() >= vectorBatchSize) {
                        submitEmbedding(embedPool, pendingEmbeds, new ArrayList<>(batch));
                        batch.clear();
                    }
                } catch (Exception ex) {
                    log.warn("Skipping file {} in {}: {}", fetched.path(), repo.getFullName(), ex.getMessage());
                }

                processed++;
                if (processed % PROGRESS_EVERY_N_FILES == 0 || processed == filesToIndex.size()) {
                    updateProgress(repoId, filesToIndex.size(), processed, totalChunks, IndexStatus.INDEXING, null);
                }
            }

            if (!batch.isEmpty()) {
                submitEmbedding(embedPool, pendingEmbeds, batch);
                batch.clear();
            }
            awaitEmbeds(pendingEmbeds);

            int storedChunks = countStoredChunks(repoId);
            if (totalChunks == 0 && !filesToIndex.isEmpty() && storedChunks == 0) {
                markFailed(repoId, "No files could be indexed");
                return;
            }

            markReady(repoId, repoFiles.size(), repoFiles.size(), storedChunks, repo.getFullName());
            log.info("Indexed {} in {} ms ({} files, {} unchanged, {} new chunks, {} stored)",
                    repo.getFullName(), System.currentTimeMillis() - startedAt, repoFiles.size(),
                    repoFiles.size() - filesToIndex.size(), totalChunks, storedChunks);
        } finally {
            fetchPool.shutdownNow();
            embedPool.shutdownNow();
        }
    }

    private record RepoFile(String path, String sha) {
    }

    private record FetchedFile(String path, String sha, String content) {
    }

    private String fetchWithRetry(String token, Repository repo, String path) throws Exception {
        int attempt = 0;
        while (true) {
            try {
                String content = gitHubApiClient.getFileContent(token, repo.getOwner(), repo.getName(), path);
                rateLimiter.pause();
                return content;
            } catch (Exception ex) {
                attempt++;
                if (attempt >= 3 || !isRetryable(ex)) {
                    throw ex;
                }
                sleepQuietly(500L * attempt);
            }
        }
    }

    private void submitEmbedding(ExecutorService embedPool, List<Future<?>> pending, List<Document> documents)
            throws InterruptedException {
        pending.add(embedPool.submit(() -> embedWithRetry(documents)));
        while (pending.size() >= Math.max(1, embedConcurrency) * 2) {
            awaitEmbed(pending.remove(0));
        }
    }

    private void awaitEmbeds(List<Future<?>> pending) {
        while (!pending.isEmpty()) {
            awaitEmbed(pending.remove(0));
        }
    }

    private static void awaitEmbed(Future<?> future) {
        try {
            future.get();
        } catch (ExecutionException ex) {
            throw new IllegalStateException(rootMessage(ex), ex.getCause());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while embedding", ex);
        }
    }

    private void embedWithRetry(List<Document> documents) {
        int attempt = 0;
        while (true) {
            try {
                vectorStore.add(documents);
                return;
            } catch (Exception ex) {
                attempt++;
                if (attempt >= embedRetries || !isRetryable(ex)) {
                    throw ex;
                }
                log.warn("Embedding batch failed ({}). Retry {}/{}", rootMessage(ex), attempt, embedRetries);
                sleepQuietly(1000L * attempt);
            }
        }
    }

    private static boolean isRetryable(Throwable ex) {
        String message = rootMessage(ex).toLowerCase(Locale.ROOT);
        if (message.contains("credit") || message.contains("api key") || message.contains("unauthorized")) {
            return false;
        }
        return message.contains("429") || message.contains("rate limit")
                || message.contains("timeout") || message.contains("timed out")
                || message.contains("502") || message.contains("503") || message.contains("504")
                || message.contains("connection reset");
    }

    private static String rootMessage(Throwable ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return String.valueOf(root.getMessage());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while backing off", ex);
        }
    }


    @SuppressWarnings("unchecked")
    private List<RepoFile> listIndexableFiles(Map<String, Object> tree) {
        if (tree == null || tree.get("tree") == null) {
            return List.of();
        }

        List<Map<String, Object>> entries = (List<Map<String, Object>>) tree.get("tree");
        return entries.stream()
                .filter(entry -> "blob".equals(String.valueOf(entry.get("type"))))
                .filter(entry -> {
                    String path = String.valueOf(entry.get("path"));
                    long size = entry.get("size") instanceof Number n ? n.longValue() : 0L;
                    return fileFilter.isEligible(path, size, maxFileBytes);
                })
                .map(entry -> new RepoFile(
                        String.valueOf(entry.get("path")),
                        String.valueOf(entry.get("sha"))))
                .toList();
    }

    private void deleteExistingVectors(String repoId) {
        try {
            var filter = new FilterExpressionBuilder().eq(RagSettings.METADATA_REPO_ID, repoId).build();
            vectorStore.delete(filter);
        } catch (Exception ex) {
            log.warn("Could not delete existing vectors for repo {}: {}", repoId, ex.getMessage());
        }
    }

    private void deleteStaleVectors(UUID repoId, List<RepoFile> repoFiles, Map<String, String> indexedShas) {
        Map<String, String> currentShas = repoFiles.stream()
                .collect(Collectors.toMap(RepoFile::path, RepoFile::sha, (a, b) -> a));

        Set<String> stalePaths = new HashSet<>();
        indexedShas.forEach((path, sha) -> {
            if (!Objects.equals(sha, currentShas.get(path))) {
                stalePaths.add(path);
            }
        });
        if (stalePaths.isEmpty()) {
            return;
        }

        try {
            var builder = new FilterExpressionBuilder();
            var filter = builder.and(
                    builder.eq(RagSettings.METADATA_REPO_ID, repoId.toString()),
                    builder.in("filePath", stalePaths.stream().map(path -> (Object) path).toList()))
                    .build();
            vectorStore.delete(filter);
            log.info("Removed vectors for {} changed or deleted files", stalePaths.size());
        } catch (Exception ex) {
            log.warn("Could not remove stale vectors for repo {}: {}", repoId, ex.getMessage());
        }
    }

    private String vectorTable() {
        if (!vectorTableName.matches("[A-Za-z0-9_]+")) {
            throw new IllegalStateException("Invalid pgvector table name: " + vectorTableName);
        }
        return vectorTableName;
    }

    private Map<String, String> loadIndexedFileShas(UUID repoId) {
        String sql = "select distinct metadata->>'filePath' as path, metadata->>'fileSha' as sha "
                + "from " + vectorTable() + " where metadata->>'repoId' = ?";
        try {
            return jdbcTemplate.query(sql, (ResultSetExtractor<Map<String, String>>) rs -> {
                Map<String, String> shas = new HashMap<>();
                while (rs.next()) {
                    String path = rs.getString("path");
                    String sha = rs.getString("sha");
                    if (path != null && sha != null) {
                        shas.put(path, sha);
                    }
                }
                return shas;
            }, repoId.toString());
        } catch (Exception ex) {
            log.warn("Could not read indexed file hashes for repo {}: {}", repoId, ex.getMessage());
            return Map.of();
        }
    }

    private int countStoredChunks(UUID repoId) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "select count(*) from " + vectorTable() + " where metadata->>'repoId' = ?",
                    Integer.class, repoId.toString());
            return count == null ? 0 : count;
        } catch (Exception ex) {
            log.warn("Could not count stored chunks for repo {}: {}", repoId, ex.getMessage());
            return 0;
        }
    }

      @Transactional
    protected void updateProgress(
            UUID repoId,
            int total,
            int processed,
            int chunks,
            IndexStatus status,
            String error) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setFilesTotal(total);
            repo.setFilesProcessed(processed);
            repo.setChunkCount(chunks);
            repo.setIndexStatus(status);
            repo.setErrorMessage(error);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

      @Transactional
    protected void markReady(UUID repoId, int totalFiles, int processedFiles, int totalChunks, String fullName) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.READY);
            repo.setFilesTotal(totalFiles);
            repo.setFilesProcessed(processedFiles);
            repo.setChunkCount(totalChunks);
            repo.setIndexedAt(Instant.now());
            repo.setErrorMessage(null);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
        log.info("Indexed {} files ({} chunks) for {}", processedFiles, totalChunks, fullName);
    }

     @Transactional
    protected void markFailed(UUID repoId, String message) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage(message != null && message.length() > 2000
                    ? message.substring(0, 2000)
                    : message);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

}
