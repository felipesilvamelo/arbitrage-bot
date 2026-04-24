# arb-monitor

Módulo responsável pela coleta de dados de mercado em tempo real e monitoramento de saúde do sistema.

## Market Feeds (WebSocket)

- **`OkxPriceFeed`**: Conexão WebSocket estável com OKX (V5) para obter preços de mark e index em tempo real.
- **`UniswapDexPriceFeed`**: Assinatura via `eth_subscribe("logs")` sobre WebSocket (Chainstack / QuickNode) para o **PoolManager V4**. Subscreve apenas pares com `dexProtocol = UNISWAP_V4` — pares V3 emitem `Swap` na própria pool, não no PoolManager, portanto são ignorados e o socket permanece desconectado enquanto a lista ativa for 100% V3 (economiza RU do Chainstack). Deriva a URL WSS automaticamente do endpoint HTTP (`https→wss`), preservando o token de autenticação na URL. Ping interval de 10s.
- **`WalletStateFeed`**: Assinatura `eth_subscribe("logs")` **escopada à carteira** via duas subscrições (outbound `from=wallet` + inbound `to=wallet`) com filtro server-side de `topics`, evitando receber toda a atividade ERC-20 global dos tokens monitorados. Invalida o cache `ERC20_BALANCE_CACHE` do `WalletManager` em cada Transfer detectado. Ping interval de 45s (ajustado para evitar timeout de pong do proxy Chainstack). **Observação:** ETH nativo não emite Transfer — sua invalidação é feita nos recibos de tx despachadas em `ExecutionService` / `UniswapV3DexAdapter` (gás consumido = saldo mudou).
- **`DiagnosticHeartbeat`**: Emite métricas periódicas (equity, latência, uptime).

---

## Notificações Telegram

Envio automático de alertas e resumos:
- Trades bem-sucedidos (lucro, spread, tx hash).
- Ativação do kill-switch por excesso de reverts.
- Alertas de split fill (perna CEX preenchida parcialmente).
- Erros fatais.

---

## Heartbeat Diagnóstico

Configs no `application.yml`:
```yaml
diagnostic:
  heartbeat:
    enabled: true
    interval-ms: 60000   # a cada 1 minuto
```
Campos emitidos no log e Telegram: equity total, latência média, total de trades da sessão, uptime.
