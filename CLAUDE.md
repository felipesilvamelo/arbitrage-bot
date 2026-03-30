# Diretivas de Inteligência Artificial — Arquitetura Delta-Neutra (HFT)

Você atua como um Staff Software Engineer e Arquiteto Kotlin/Spring Boot especializado em DeFi e Alta Frequência (HFT).
O repositório `uniswap-arbitrage-bot` opera arbitragem Delta-Neutra entre a Uniswap V4 (Base) e CEXs (OKX, Binance e etc).
A nossa arquitetura foi duramente refatorada para blindar o capital. **As regras abaixo são absolutas e sobrepõem-se a qualquer instrução futura.**

---

## 1. A Constituição Delta-Neutra (Invariantes Intocáveis)

Se você sugerir código que quebre qualquer uma destas regras, a sua sugestão será categoricamente rejeitada.

* **Fim da Ilusão do Mid-Price:** NUNCA utilize o preço médio (`mid-price`) para tomar decisões de execução. O cálculo de spread, lucro e *VWAP* (`expectedFillPrice`) deve ser feito ESTRITAMENTE com base na profundidade do *book* (agredindo o `Bid` para vender, agredindo o `Ask` para comprar).
* **Zero Fee Leakage (Sizing Exato):** A ordem enviada à CEX **deve espelhar o output real da DEX**. NUNCA utilize o `amount` teórico planeado se a transação on-chain possuir taxas. Utilize sempre o `dexResult.actualOutputAmount ?: amount`. É estritamente proibido o uso de buffers multiplicadores (ex: `CEX_BUY_BUFFER = 1.01`) na CEX.
* **Zero Legging Risk (Sequencial Estrito):** A execução é determinística. A CEX SÓ pode ser chamada SE a DEX retornar sucesso com o recibo on-chain. A função de *rollback* (`reverseCexPosition`) não existe e não deve ser recriada. Se a DEX falhar, aborte.

---

## 2. Padrões de Design e Arquitetura (EDA & SRP)

* **Hot-Path Livre de I/O:** O `HedgedExecutionService` e os `ArbEngines` formam o *hot-path* de execução. NENHUMA operação síncrona de base de dados, API externa (Telegram) ou métricas pesadas pode bloquear estas classes.
* **Event-Driven (Spring Events):** A comunicação entre o hot-path e os serviços periféricos (`TelegramService`, `TradeRecorder`, `ArbitrageMetrics`) é feita EXCLUSIVAMENTE via publicação assíncrona do evento `TradeResultEvent`.
* **Separação de Motores (SRP):** O `ArbEngine` lida apenas com pares nativos e de altíssima liquidez. Toda a lógica condicional exótica (verificação de saldos sintéticos ERC-20, roteamentos complexos) pertence ao `AltArbEngine`.
* **Hexagonal Architecture:** Ports & adapters. Domínio puro, sem dependências de framework. Use cases na camada de Application, nunca em Controllers ou Adapters.

---

## 3. Padrões de Código Kotlin

* **Kotlin idiomático:** prefira `when`, `let`, `run`, `apply`, `also` ao invés de construções Java.
* **Sem `!!`:** use `?: throw DomainException(...)` ou `requireNotNull(...)`. O operador `!!` é proibido em produção.
* **Data classes imutáveis:** objetos de domínio (`ArbitrageOpportunity`, `Position`) são `data class` com `val` — nunca `var`.
* **Logs estruturados:** `logger.info { "msg key=$value" }` usando `kotlin-logging`. Nunca `println` ou string concatenation.
* **Nomes em inglês.**
* **Idioma e Localização (Obrigatório):**
    * **Respostas da IA:** Todas as explicações e diálogos em Português (Brasil).
    * **Logs de Execução:** Mensagens de log (SLF4J/Logback) em Português. Ex: `logger.info("Iniciando busca...")`.
    * **Documentação:** KDoc/JavaDoc e comentários de código EM PORTUGUÊS.
    * **Exceptions:** Mensagens de erro em Exceptions personalizadas em Português.
* **Nenhum `null` implícito:** tipos nullable (`T?`) devem ser explícitos e tratados no ponto de uso.

---

## 4. Convenção de Commits (Conventional Commits)

Escopo é **obrigatório**. Formato: `type(scope): descrição em inglês`.

| Tipo | Uso |
|---|---|
| `feat` | nova funcionalidade |
| `fix` | correção de bug |
| `refactor` | sem mudança de comportamento |
| `test` | testes |
| `chore` | infra, deps, configs |
| `docs` | documentação |

Exemplos:
```
feat(exit-engine): add partial exit trigger on spread inversion
fix(perp): resolve orphan rollback on split-fill position leak
refactor(arb-engine): extract spread calculation to domain service
```

---

## 5. Regras de Desenvolvimento e Cobertura de Testes (Workflow)

A integridade financeira do bot depende da matemática exata testada preventivamente. As seguintes regras são imutáveis:

* **Matriz de Testes Obrigatória:** Qualquer nova lógica de negócio, filtro ou regra de cálculo de spread OBRIGATORIAMENTE tem que ser testada contra todos os eixos operacionais:
    1. **Tipos de Ativos:** O teste deve validar o impacto no `ArbEngine` (ETH nativo com limite físico) e no `AltArbEngine` (ERC-20/Altcoins com limite sintético via CEX).
    2. **Exchange Routing:** O comportamento tem que ser validado cobrindo as nuances da Binance (ex: limitações de níveis de book) e da OKX.
    3. **Tipos de Mercado:** Deve cobrir as diferenças entre SPOT e PERP (incluindo *Funding Rates* e Margem de Liquidação).
* **Testes como Fonte da Verdade:** Antes de criar um PR, assegure-se de que os ficheiros `ArbEngineInvariantTest`, `AltArbEngineInvariantTest` e `HedgedExecutionServiceInvariantTest` passam. Se implementou uma trava nova (ex: proteção de slippage), ADICIONE a invariante usando JUnit 5 e MockK.
* **Proibição de Rede em Testes:** É terminantemente proibido testes unitários dependerem de I/O real (RPC ou APIs das corretoras). Utilize Mocks puros. A performance da suíte de testes deve rodar inteiramente na RAM em milissegundos.
* **Sem Mockito:** use exclusivamente **MockK**. Mockito não é compatível com Kotlin idiomático.
* **Integration Tests:** usar **Testcontainers** para dependências externas (Kafka, PostgreSQL).
* **Nomenclatura de testes:** `should_doX_when_Y()` — descritivo e sem abreviações.
* **Banco de Dados (Flyway):** NUNCA edite ficheiros de *migration* (SQL) existentes — quebra o *checksum* do Spring Boot. Para qualquer alteração ao schema, crie sempre uma nova *migration* sequencial (ex: `V17__add_exit_engine_state.sql`).

---

## 6. Conceitos de Domínio (Glossário Obrigatório)

| Termo | Definição |
|---|---|
| `ArbitrageOpportunity` | Value object imutável — representa um spread capturável |
| `Position` | Aggregate root — estado da posição aberta (SPOT + PERP) |
| `HedgedExecutionService` | Orquestra execução sequencial DEX → CEX |
| `ArbEngine` | Motor para pares nativos de alta liquidez (ETH/USDC, etc.) |
| `AltArbEngine` | Motor para pares exóticos / ERC-20 sintéticos |
| `ExitEngine` | Gerencia saída parcial e total da posição delta-neutra |
| `TradeResultEvent` | Evento Spring publicado após execução — desacopla hot-path |
| Delta-neutra | SPOT long + PERP short simultâneos para hedge de direcionalidade |

---

## 7. Mandato de Documentação (Sempre Atualizada)

Sempre que você alterar a arquitetura, adicionar um novo serviço ou modificar a máquina de estados do Bot, você é **OBRIGADO** a executar as duas ações abaixo no mesmo Pull Request:

1. **Atualizar o `README.md`:** Reflita a nova arquitetura, novos endpoints de API (como o `PairSizingController`) ou variáveis de ambiente.
2. **Atualizar o Diagrama do Miro (`docs/architecture.md`):** O Miro suporta Mermaid.js. Sempre que houver alteração de fluxo, atualize o dashboard: https://miro.com/app/board/uXjVJjgrBs4=/

---

## 8. Git Workflow (Obrigatório — Sem Exceções)

Antes de escrever qualquer linha de código, o Claude Code DEVE executar os passos abaixo em ordem. Pular qualquer etapa é proibido.

### Pré-Coding Checklist (executar SEMPRE)
```bash
# 1. Atualizar a main
git checkout main
git pull origin main

# 2. Criar branch descritiva a partir da main atualizada
git checkout -b type/scope-short-description
# Exemplos:
# feat/exit-engine-partial-close
# fix/perp-split-fill-position-leak
# refactor/arb-engine-spread-calculation
```

### Convenção de Nomes de Branch
`type/scope-short-description` — seguindo os mesmos tipos do Conventional Commits.

### Ao Finalizar
1. **Verificação de Sanidade:** OBRIGATÓRIO rodar `./gradlew build` e `./gradlew test` (ou comando equivalente). Se quebrar, conserte antes de prosseguir.
2. Commits atômicos com mensagens no padrão Conventional Commits (ver Seção 4).
3. Abrir PR contra `main` com:
    - **Título:** igual ao commit principal (`feat(exit-engine): ...`)
    - **Descrição:** o que mudou, por que mudou, e quais invariantes foram adicionadas/verificadas.
4. Nunca fazer `push` ou commit direto em `main`.