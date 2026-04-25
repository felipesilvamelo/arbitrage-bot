# Metabase — Perp Positions Live Dashboard

Dashboard de monitoramento ao vivo das posições PERP delta-neutras
(camadas 1–3 do PR de monitoramento PERP).

- URL: http://localhost:3100/dashboard/3
- Database (Metabase id=2): `arbbot` (Postgres)
- Fontes: view `v_perp_positions_live` (V35) e tabela `perp_position_snapshots` (V35)

## Cards

| id  | Nome                                    | Display | Fonte                        |
| --- | --------------------------------------- | ------- | ---------------------------- |
| 57  | Posições PERP — Tabela ao vivo          | table   | `v_perp_positions_live`      |
| 58  | Posições PERP abertas (count)           | scalar  | `v_perp_positions_live`      |
| 59  | PnL estimado total (USD)                | scalar  | `v_perp_positions_live`      |
| 60  | Buffer até liquidação por hedge (%)     | row     | `v_perp_positions_live`      |
| 61  | Histórico do buffer de liquidação (24h) | line    | `perp_position_snapshots`    |
| 62  | PnL estimado ao longo do tempo (24h)    | line    | `perp_position_snapshots`    |

## Layout (grid 24 col)

```
[ 58: count 6x3 ] [ 59: pnl total 6x3 ] [ 60: buffer por hedge 12x3 ]
[                57: tabela ao vivo (24x6)                          ]
[ 61: histórico buffer 12x6 ] [ 62: histórico pnl 12x6              ]
```

## Versionamento

Os JSONs em `docs/metabase/` são exports da API REST e servem como fonte
de verdade caso o H2 interno da Metabase precise ser recriado. Para
reconstruir, faça `POST /api/card` com cada `card-*.json` (ajustando o
`database` id se necessário) e `POST /api/dashboard` + `PUT /api/dashboard/{id}/cards`
com `perp-positions-live-dashboard.json`.

## Recriação automática

Há um script utilitário em `docs/metabase/recreate.sh` (idempotente,
re-aplica os JSONs via API).
