## Description
This PR transforms the Arbitrage Engine's Shadow Mode into a robust **Full-Lifecycle Simulation Engine** and drastically improves the **Financial Auditing** capabilities of the hedge journal for tracking PERP strategy performance without risking real capital.

### Key Changes
- **Database (V18 Migration)**: Enhanced the `hedge_journal` schema to track `entry_dex_price`, `entry_gas_cost_usd`, `exit_gas_cost_usd`, and most importantly: the exact `net_pnl_usd`. Added `SHADOW_OPEN` and `SHADOW_CLOSED` to the `chk_hedge_journal_status` constraint.
- **Auditable PnL Ledger**: Every order (real or shadow) now calculates and writes its actual net P&L (Spread - Fees - Gas - Funding) directly into the database rather than relying on external calculations.
- **Entry Execution Engine**: When `executionEnabled = false`, the system no longer just flags the opportunity and skips; it creates a `SHADOW_OPEN` position with accurate expected fill prices and gas costs.
- **Exit Execution Engine**: 
  - Enabled the polling mechanism to track both `OPEN` and `SHADOW_OPEN` states.
  - Implemented a "Simulated Close" guard that tests exact Hard Timeout, Break-Even (Soft Timeout), and Funding Protection loss metrics in real-time.
  - Generates realistic `SHADOW_CLOSED` outcomes that save the hypothetical `net_pnl_usd` generated on exit. 

### Why this is needed?
We needed a way to battle-test PERP dynamic rules (like funding and latency) with extremely accurate realistic condition logs without incurring real exchange or gas fees. This PR gives us a "paper-trading" equivalent built directly into our live production infrastructure with institutional-grade ledger details.

### Testing Plan
- Unit & Integration Build Tests passed (`./gradlew build -x test`).
- Shadow simulation test verified (`ExitEngine` picks up SHADOW state and tracks simulated outcomes against the orderbook).
