# Jvs Together WebSocket

Backend migrado de Rust para Java 21 e Spring Boot. O servidor aceita WebSocket nativo em `ws://localhost:9001/` e mantém o estado autoritativo das salas em memória.

## Executar

Requisitos: JDK 21+ e Maven 3.9+.

```bash
mvn spring-boot:run
```

Para validar a aplicação: `mvn test` e `mvn package`. A YouTube Data API é opcional para validar e obter o título do vídeo — configure `YOUTUBE_API_KEY` no ambiente; sem a chave, o servidor extrai o ID da URL e usa o ID como título. Porta padrão `9001` (`SERVER_PORT`) e intervalo de sincronização periódica padrão `4000` ms (`SYNC_INTERVAL_MS`).

Docker: `docker build -t jvs-together-websocket .` e `docker run -p 9001:9001 -e YOUTUBE_API_KEY=... jvs-together-websocket`.

## Contrato WebSocket

### Mensagens do cliente → servidor
- `sendToRoom` / `JOIN` `{ roomId }`: entra na sala e recebe histórico, lista de clientes e `SYNC_STATE` imediato (`reason: "JOIN"`).
- `setName` `{ name, roomId }`: define o nome do participante e atualiza `connectedClients`.
- `setVideo` / `CHANGE_VIDEO` `{ url, roomId }` (ou `videoId`): altera o vídeo atual da sala (reinicia em `0.0`, `PAUSED`, `playbackRate: 1.0`), atualiza histórico e transmite `SYNC_STATE` (`reason: "VIDEO_CHANGE"`).
- `PLAY` `{ roomId, videoId?, videoTime?, playbackRate? }` (e alias legado `setPlaying` com `status: true`).
- `PAUSE` `{ roomId, videoId?, videoTime? }` (e alias legado `setPlaying` com `status: false`).
- `SEEK` / `seeked` `{ roomId, videoId?, videoTime, status? }`.
- `SET_PLAYBACK_RATE` / `setPlaybackRate` `{ roomId, playbackRate, videoTime? }`.
- `REQUEST_SYNC` / `requestSync` `{ roomId }`: solicita um `SYNC_STATE` imediato para a sessão atual.
- `PING` `{ clientTime }`: responde com `PONG` `{ clientTime, serverTime }` para medição de RTT/latência no cliente.

### Estado autoritativo (`SYNC_STATE`)
Enviado no late join, em toda mutação de reprodução/vídeo e periodicamente (heartbeat configurável via `SYNC_INTERVAL_MS`, padrão 4000 ms):

```json
{
  "type": "SYNC_STATE",
  "roomId": "room-123",
  "videoId": "youtube-video-id",
  "videoUrl": "https://www.youtube.com/watch?v=youtube-video-id",
  "status": "PLAYING",
  "videoTime": 125.5,
  "lastUpdatedAt": 1795900000000,
  "serverTime": 1795900000000,
  "playbackRate": 1.0,
  "version": 42,
  "forceSync": false,
  "reason": "PERIODIC"
}
```

Quando `status == PLAYING`, o servidor projeta o tempo atual no instante do envio:
`videoTime = storedVideoTime + ((now - lastUpdatedAt) / 1000.0) * playbackRate`.
Quando `status == PAUSED`, `videoTime` permanece congelado.

## Sincronização e concorrência

Cada sala serializa mutações com lock dedicado e incrementa `version` monotonicamente em cada atualização de estado. O armazenamento é em memória: reiniciar o processo limpa salas e histórico.
