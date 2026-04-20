# arb-monitor

Módulo responsável pela coleta de dados de mercado em tempo real e monitoramento de saúde do sistema.

## Market Feeds (WebSocket)

- **`OkxPriceFeed`**: Conexão WebSocket estável com OKX (V5) para obter preços de mark e index em tempo real.
- **`UniswapDexPriceFeed`**: Assinatura via `eth_subscribe("logs")` sobre WebSocket (Chainstack / QuickNode). Deriva a URL WSS automaticamente do endpoint HTTP (`https→wss`), preservando o token de autenticação na URL. Ping interval de 10s para evitar encerramento silencioso pelo proxy reverso da Chainstack.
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
