# devPilot

An AI assistant for your GitHub repositories: sign in with GitHub, index a repo, then chat with it and get answers grounded in your actual code, with file citations.

## Features

- GitHub OAuth 2.0 login (session-based, tokens encrypted at rest)
- Repository sync from your GitHub account
- Asynchronous code indexing with live progress
- RAG chat over your codebase with streamed (SSE) answers and citations
- Incremental re-indexing: unchanged files are skipped using Git blob SHAs
- Parallel file fetching and batched embeddings with retry/backoff on rate limits

## Architecture

```
Next.js frontend (:3000)
        │  REST + SSE, session cookie
        ▼
Spring Boot API (:8080) ──► GitHub API
        │        │
        │        └────────► Google Gemini (chat + embeddings)
        ▼
PostgreSQL + pgvector (:5433 via Docker)
```

## Tech stack

| Layer | Technology |
|---|---|
| Frontend | Next.js 16 (App Router), React 19, TypeScript, Tailwind CSS 4, shadcn/ui, TanStack Query |
| Backend | Spring Boot 4, Java 21, Spring AI, Spring Security (OAuth2 client), Spring Data JPA |
| Database | PostgreSQL 16 + pgvector |
| AI | Local ONNX embeddings (all-MiniLM-L6-v2) + Google Gemini chat (`gemini-2.5-flash`) |

## How it works

**Indexing** (`IndexingService`): fetch the repo tree from GitHub, filter to source files, download them in parallel, split them into token-sized chunks (`CodeChunker`), embed the chunks locally with an ONNX model (no API quota), and store the vectors in pgvector with `repoId`, `filePath`, `language`, `fileSha`, and `chunkIndex` metadata.

**Chat** (`ChatService` → `CodeContextRetriever` → `ChatStreamHandler`): embed the question, retrieve the top 8 most similar chunks for that repo, build a system + user prompt, stream the model's answer over SSE, and persist the reply with citations.

## Local setup

Prerequisites: Node.js 20+, Java 21+, Docker.

```bash
# 1. Database
docker compose up -d postgres

# 2. Backend
cd backend
cp src/main/resources/application.properties.example src/main/resources/application.properties
# fill in your credentials
./mvnw spring-boot:run

# 3. Frontend
cd client
npm install
cp .env.example .env.local
npm run dev
```

Open http://localhost:3000.

## Configuration

Backend (`application.properties`, gitignored):

| Property | Description |
|---|---|
| `spring.ai.google.genai.api-key` | Google Gemini API key |
| `spring.security.oauth2.client.registration.github.client-id` | GitHub OAuth App client ID |
| `spring.security.oauth2.client.registration.github.client-secret` | GitHub OAuth App client secret |
| `spring.datasource.url` | PostgreSQL JDBC URL |
| `app.frontend-url` | Frontend origin used for OAuth redirects |
| `app.cors.allowed-origins` | Allowed browser origins |
| `app.token-encryptor-password` / `-salt` | Key material for encrypting GitHub tokens |
| `app.indexing.fetch-concurrency` | Parallel GitHub downloads (default 6) |
| `app.indexing.embed-concurrency` | Parallel embedding batches (default 3) |
| `app.indexing.incremental` | Skip unchanged files on re-index (default true) |

Create a GitHub OAuth App with callback URL `http://localhost:8080/login/oauth2/code/github`.

Frontend (`client/.env.local`):

| Variable | Description |
|---|---|
| `NEXT_PUBLIC_API_BASE_URL` | Backend base URL (default `http://localhost:8080`) |

## Deployment

- Frontend: Vercel
- Backend: Render (or any Java/Docker host)
- Database: Neon or any managed PostgreSQL with the `vector` extension

Set the OAuth callback to `https://<backend-host>/login/oauth2/code/github` and the homepage to `https://<frontend-host>`. Because frontend and backend live on different sites, the session cookie needs `SameSite=None; Secure`.

## Acknowledgements

Originally based on [Aestheticsuraj234/devPilot](https://github.com/Aestheticsuraj234/devPilot), with Gemini integration, performance work on the indexing pipeline, incremental indexing, and deployment setup added.
