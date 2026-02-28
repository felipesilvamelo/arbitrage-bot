import os
import shutil
from pathlib import Path

# 1. Move DashboardTUI to arb-core
dash_src = Path('arb-app/src/main/kotlin/com/uniswap/lab/app/dashboard/DashboardTUI.kt')
if dash_src.exists():
    dash_dest = Path('arb-core/src/main/kotlin/com/uniswap/lab/core/dashboard/DashboardTUI.kt')
    dash_dest.parent.mkdir(parents=True, exist_ok=True)
    
    content = dash_src.read_text()
    content = content.replace('package com.uniswap.lab.app.dashboard', 'package com.uniswap.lab.core.dashboard')
    dash_dest.write_text(content)
    dash_src.unlink()

# 2. Fix BlockchainConfig $ interpolation issue
bc_path = Path('arb-core/src/main/kotlin/com/uniswap/lab/core/config/BlockchainConfig.kt')
if bc_path.exists():
    content = bc_path.read_text()
    content = content.replace('@org.springframework.beans.factory.annotation.Value("${blockchain.rpc-url}")', '@org.springframework.beans.factory.annotation.Value("\\${blockchain.rpc-url:}")')
    content = content.replace('@org.springframework.beans.factory.annotation.Value("${blockchain.private-key}")', '@org.springframework.beans.factory.annotation.Value("\\${blockchain.private-key}")')
    bc_path.write_text(content)

# 3. Add spring-web to arb-core build.gradle.kts and update dependencies
Path('arb-core/build.gradle.kts').write_text('''
plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
}
dependencies {
    implementation(project(":arb-monitor"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-web")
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
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.web3j:core:4.10.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
''')

# 4. Fix import replacements in all kt files
replacements = {
    "com.uniswap.lab.app.dashboard.DashboardTUI": "com.uniswap.lab.core.dashboard.DashboardTUI"
}

for p in Path('.').rglob('*.kt'):
    if p.is_file():
        content = p.read_text()
        for old, new in replacements.items():
            content = content.replace(old, new)
        p.write_text(content)

