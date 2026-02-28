import os
import re
from pathlib import Path

# 1. Create PriceFeed interface in arb-core
pf_path = Path('arb-core/src/main/kotlin/com/uniswap/lab/core/monitor/PriceFeed.kt')
pf_path.parent.mkdir(parents=True, exist_ok=True)
pf_path.write_text('''package com.uniswap.lab.core.monitor

import java.math.BigDecimal

interface PriceFeed {
    fun getLatestPrice(): BigDecimal?
}
''')

# 2. Modify CoinbasePriceFeed to implement PriceFeed
cb_path = Path('arb-monitor/src/main/kotlin/com/uniswap/lab/monitor/CoinbasePriceFeed.kt')
if cb_path.exists():
    content = cb_path.read_text()
    if 'import com.uniswap.lab.core.monitor.PriceFeed' not in content:
        content = content.replace('import org.springframework.stereotype.Service', 'import org.springframework.stereotype.Service\\nimport com.uniswap.lab.core.monitor.PriceFeed')
    content = content.replace('class CoinbasePriceFeed(', 'class CoinbasePriceFeed(\\n')
    content = content.replace('class CoinbasePriceFeed\\n(', 'class CoinbasePriceFeed(')
    if 'implements PriceFeed' not in content and ': PriceFeed' not in content:
        content = re.sub(r'class CoinbasePriceFeed(\([^\)]*\))?\s*\{', r'class CoinbasePriceFeed\1 : PriceFeed {', content)
    content = content.replace('fun getLatestPrice()', 'override fun getLatestPrice()')
    cb_path.write_text(content)

# 3. Replace CoinbasePriceFeed with PriceFeed in arb-core
for kt_file in Path('arb-core').rglob('*.kt'):
    content = kt_file.read_text()
    content = content.replace('import com.uniswap.lab.monitor.CoinbasePriceFeed', 'import com.uniswap.lab.core.monitor.PriceFeed')
    content = content.replace('CoinbasePriceFeed', 'PriceFeed')
    kt_file.write_text(content)

# 4. Fix build.gradle.kts dependencies
# arb-core should NO LONGER depend on arb-monitor
core_build = Path('arb-core/build.gradle.kts')
core_build.write_text('''plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.web3j:core:4.10.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
''')

# arb-monitor MUST depend on arb-core (for PriceFeed and ExecutionService)
mon_build = Path('arb-monitor/build.gradle.kts')
mon_build.write_text('''plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-core"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.web3j:core:4.10.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
''')

