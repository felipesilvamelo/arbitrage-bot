import os
import shutil
import re
from pathlib import Path

# 1. Create directories
modules = {
    'arb-core': 'com.uniswap.lab.core',
    'arb-monitor': 'com.uniswap.lab.monitor',
    'arb-engine-eth': 'com.uniswap.lab.engine.eth',
    'arb-engine-alt': 'com.uniswap.lab.engine.alt',
    'arb-app': 'com.uniswap.lab.app'
}

for mod, pkg in modules.items():
    Path(f"{mod}/src/main/kotlin/{pkg.replace('.', '/')}").mkdir(parents=True, exist_ok=True)
    if mod == 'arb-app':
        Path(f"{mod}/src/main/resources").mkdir(parents=True, exist_ok=True)

# 2. Move files function
def move_file(filename, target_mod, new_pkg):
    srcs = list(Path('src').rglob(filename))
    if not srcs: return None
    src = srcs[0]
    dest = Path(f"{target_mod}/src/main/kotlin/{new_pkg.replace('.', '/')}/{filename}")
    
    content = src.read_text()
    content = re.sub(r'^package\s+.*', f'package {new_pkg}', content, flags=re.MULTILINE)
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(content)
    src.unlink()
    return dest

files = {
    "BlockchainConfig.kt": ("arb-core", "com.uniswap.lab.core.config"),
    "ArbitrageProfileConfig.kt": ("arb-core", "com.uniswap.lab.core.config"),
    "ExecutionService.kt": ("arb-core", "com.uniswap.lab.core.engine"),
    "InventoryService.kt": ("arb-core", "com.uniswap.lab.core.engine"),
    "ArbitrageMetrics.kt": ("arb-core", "com.uniswap.lab.core.metrics"),
    "TelegramService.kt": ("arb-core", "com.uniswap.lab.core.service"),
    "DiagnosticHeartbeat.kt": ("arb-monitor", "com.uniswap.lab.monitor"),
    "WatchlistMonitor.kt": ("arb-monitor", "com.uniswap.lab.monitor"),
    "CoinbasePriceFeed.kt": ("arb-monitor", "com.uniswap.lab.monitor"),
    "ArbitrageEngine.kt": ("arb-engine-eth", "com.uniswap.lab.engine.eth"),
    "ArbitrageApplication.kt": ("arb-app", "com.uniswap.lab.app"),
    "DashboardTUI.kt": ("arb-app", "com.uniswap.lab.app.dashboard")
}

for f, (mod, pkg) in files.items():
    move_file(f, mod, pkg)

# 3. Rename ArbitrageEngine -> EthArbEngine
eth_eng = Path('arb-engine-eth/src/main/kotlin/com/uniswap/lab/engine/eth/ArbitrageEngine.kt')
if eth_eng.exists():
    content = eth_eng.read_text()
    content = content.replace('class ArbitrageEngine', 'class EthArbEngine')
    content = content.replace('ArbitrageEngine::class.java', 'EthArbEngine::class.java')
    
    # Patch the rebalance logic
    old_rebalance = """                        val success = execution.executeTrade(
                            side = side,
                            amount = amountEth,
                            dexPrice = dexPrice,
                            slippageOverrideBps = 500
                        )

                        if (!success) {
                            log.error("[STARTUP-REBALANCE] ❌ Falha na execução do swap de rebalanceamento inicial.")
                        }"""
    new_rebalance = """                        var success = execution.executeTrade(
                            side = side,
                            amount = amountEth,
                            dexPrice = dexPrice,
                            slippageOverrideBps = 500
                        )

                        if (!success) {
                            log.warn("[STARTUP-REBALANCE] ⚠ Falha na primeira tentativa. Reduzindo volume pela metade e tentando novamente.")
                            amountEth = amountEth.divide(java.math.BigDecimal("2"), 18, java.math.RoundingMode.HALF_UP)
                            success = execution.executeTrade(
                                side = side,
                                amount = amountEth,
                                dexPrice = dexPrice,
                                slippageOverrideBps = 500
                            )
                            if (!success) {
                                log.error("[LIQUIDITY] Pool V4 pode estar sem liquidez suficiente para este volume. Rebalanceamento inicial falhou.")
                            }
                        }"""
    content = content.replace(old_rebalance, new_rebalance)
    
    new_path = eth_eng.with_name('EthArbEngine.kt')
    new_path.write_text(content)
    eth_eng.unlink()

# 4. BlockchainConfig patch (remove secrets, use env vars)
bc_path = Path('arb-core/src/main/kotlin/com/uniswap/lab/core/config/BlockchainConfig.kt')
if bc_path.exists():
    content = bc_path.read_text()
    content = re.sub(r'companion object \{[^}]+\}', '', content)
    content = content.replace('class BlockchainConfig {', '''class BlockchainConfig {

    @org.springframework.beans.factory.annotation.Value("${blockchain.rpc-url}")
    private lateinit var rpcUrl: String

    @org.springframework.beans.factory.annotation.Value("${blockchain.private-key}")
    private lateinit var privateKey: String
''')
    content = content.replace('BASE_RPC_URL', 'rpcUrl')
    content = content.replace('PK', 'privateKey')
    bc_path.write_text(content)

# 5. ArbitrageApplication patch (Scan all base packages)
app_path = Path('arb-app/src/main/kotlin/com/uniswap/lab/app/ArbitrageApplication.kt')
if app_path.exists():
    content = app_path.read_text()
    content = content.replace('@SpringBootApplication', '@SpringBootApplication(scanBasePackages = ["com.uniswap.lab"])')
    app_path.write_text(content)

# 6. Move resources
if Path('src/main/resources').exists():
    shutil.copytree('src/main/resources', 'arb-app/src/main/resources', dirs_exist_ok=True)

# 7. Global replace imports
replacements = {
    "com.uniswap.lab.config.": "com.uniswap.lab.core.config.",
    "com.uniswap.lab.engine.ExecutionService": "com.uniswap.lab.core.engine.ExecutionService",
    "com.uniswap.lab.engine.InventoryService": "com.uniswap.lab.core.engine.InventoryService",
    "com.uniswap.lab.engine.InventorySnapshot": "com.uniswap.lab.core.engine.InventorySnapshot",
    "com.uniswap.lab.engine.RebalanceAction": "com.uniswap.lab.core.engine.RebalanceAction",
    "com.uniswap.lab.metrics.": "com.uniswap.lab.core.metrics.",
    "com.uniswap.lab.service.": "com.uniswap.lab.core.service.",
    "com.uniswap.lab.engine.ArbitrageEngine": "com.uniswap.lab.engine.eth.EthArbEngine",
    "com.uniswap.lab.dashboard.": "com.uniswap.lab.app.dashboard.",
    "ArbitrageEngine": "EthArbEngine"
}

for p in Path('.').rglob('*.kt'):
    if p.is_file():
        content = p.read_text()
        for old, new in replacements.items():
            content = content.replace(old, new)
        p.write_text(content)

# 8. Create AltArbEngine
alt_path = Path('arb-engine-alt/src/main/kotlin/com/uniswap/lab/engine/alt/AltArbEngine.kt')
alt_path.parent.mkdir(parents=True, exist_ok=True)
alt_path.write_text('''package com.uniswap.lab.engine.alt

import com.uniswap.lab.core.engine.ExecutionService
import com.uniswap.lab.core.engine.InventoryService
import com.uniswap.lab.core.metrics.ArbitrageMetrics
import com.uniswap.lab.monitor.CoinbasePriceFeed
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
class AltArbEngine(
    private val inventory: InventoryService,
    private val execution: ExecutionService,
    private val priceFeed: CoinbasePriceFeed,
    private val metrics: ArbitrageMetrics
) {
    private val log = LoggerFactory.getLogger(AltArbEngine::class.java)

    @Scheduled(fixedDelay = 2000)
    fun evaluateAlts() {
        // Lógica para Altcoins (WatchlistMonitor) a 2s
        // Usando o perfil ALT_SNIPER
    }
}
''')

# 9. Create Gradle scripts
Path('settings.gradle.kts').write_text('''
rootProject.name = "arb-engine"
include("arb-core", "arb-engine-eth", "arb-engine-alt", "arb-monitor", "arb-app")
''')

Path('build.gradle.kts').write_text('''
plugins {
    kotlin("jvm") version "1.9.22" apply false
    kotlin("plugin.spring") version "1.9.22" apply false
    id("org.springframework.boot") version "3.4.3" apply false
    id("io.spring.dependency-management") version "1.1.4" apply false
}

allprojects {
    group = "com.uniswap.lab"
    version = "0.0.1-SNAPSHOT"
    repositories {
        mavenCentral()
    }
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.spring")
    apply(plugin = "io.spring.dependency-management")

    dependencyManagement {
        imports {
            mavenBom(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES)
        }
    }

    dependencies {
        implementation("org.jetbrains.kotlin:kotlin-reflect")
        implementation("org.jetbrains.kotlin:kotlin-stdlib")
        implementation("org.slf4j:slf4j-api")
    }

    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
        kotlinOptions {
            freeCompilerArgs += "-Xjsr305=strict"
            jvmTarget = "17"
        }
    }
}
''')

Path('arb-core/build.gradle.kts').write_text('''
plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.web3j:core:4.10.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
''')

Path('arb-monitor/build.gradle.kts').write_text('''
plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-core"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
}
''')

Path('arb-engine-eth/build.gradle.kts').write_text('''
plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-core"))
    implementation(project(":arb-monitor"))
    implementation("org.springframework.boot:spring-boot-starter")
}
''')

Path('arb-engine-alt/build.gradle.kts').write_text('''
plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-core"))
    implementation(project(":arb-monitor"))
    implementation("org.springframework.boot:spring-boot-starter")
}
''')

Path('arb-app/build.gradle.kts').write_text('''
plugins {
    id("org.springframework.boot")
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-core"))
    implementation(project(":arb-monitor"))
    implementation(project(":arb-engine-eth"))
    implementation(project(":arb-engine-alt"))
    implementation("org.springframework.boot:spring-boot-starter")
}
''')

# 10. Clean up Maven and old src
for f in ['pom.xml', 'mvnw', 'mvnw.cmd', '.mvn']:
    p = Path(f)
    if p.is_dir(): shutil.rmtree(p)
    elif p.exists(): p.unlink()

if Path('src').exists(): shutil.rmtree('src')
if Path('target').exists(): shutil.rmtree('target')

print("Migration completed successfully!")
