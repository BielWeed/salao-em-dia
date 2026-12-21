import java.time.Duration
import java.util.Properties

import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

val distribuicao = providers.gradleProperty("distribuicao").orElse("apk").get()
if (distribuicao !in setOf("apk", "play")) {
    throw GradleException("Propriedade distribuicao inválida: \"$distribuicao\". Use \"apk\" (padrão) ou \"play\".")
}
val playBuild = distribuicao == "play"

fun publicBuildValue(name: String): String = providers.environmentVariable(name).orElse("").get()
fun javaLiteral(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""
// Chaves públicas de venda versionadas em android-app/licensing-keys.json ({"<kid>": "<SPKI base64>"}).
// Arquivo ausente, vazio ou inválido derruba o build: um APK sem chave nunca liberaria ninguém.
val licensingKeysText = providers.fileContents(layout.projectDirectory.file("licensing-keys.json")).asText
val publicLicenseKeys: String = run {
    val raw = try {
        licensingKeysText.get().trimStart('\uFEFF').trim()
    } catch (_: Exception) {
        throw GradleException("android-app/licensing-keys.json não foi encontrado. Ele guarda as chaves públicas de venda (kid -> SPKI base64).")
    }
    if (raw.isEmpty()) throw GradleException("android-app/licensing-keys.json está vazio.")
    // Chave de teste antiga (kid bf-teste-2026-09-a): recusada pelo nome E pelo conteúdo, para que trocar só o
    // kid no arquivo não a faça passar. É uma chave PÚBLICA (a privada nunca esteve neste repositório).
    val retiredKid = "bf-teste-2026-09-a"
    val retiredPublicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEuJt3+f74n0f6g6/dY6OolWEd+LF0AIbPNuGzNRW0KBilXpnnghviqCflMPxB76MgWqcaxXwseC4WZH/BuYtyjg=="
    val canonical: Map<String, String> = try {
        require(raw.length <= 16_384)
        val values = groovy.json.JsonSlurper().parseText(raw) as Map<*, *>
        require(values.size in 1..16)
        val curve = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        values.entries.associate { (id, value) ->
            require(id is String && id.length in 1..128 && value is String)
            val key = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(value))) as ECPublicKey
            require(key.params.curve == curve.curve && key.params.generator == curve.generator && key.params.order == curve.order && key.params.cofactor == curve.cofactor)
            id to Base64.getEncoder().encodeToString(key.encoded)
        }
    } catch (_: Exception) {
        throw GradleException("android-app/licensing-keys.json deve conter só kid -> chave pública EC P-256 em SPKI base64.")
    }
    if (canonical.containsKey(retiredKid) || canonical.containsValue(retiredPublicKey)) {
        throw GradleException("android-app/licensing-keys.json contém a chave de teste antiga ($retiredKid). Ela nunca pode entrar num APK; use só a chave de venda.")
    }
    groovy.json.JsonOutput.toJson(canonical)
}

val defaultUpdateManifestUrl = "https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json"

fun validateUpdateManifestUrl(url: String) {
    try {
        val uri = URI(url)
        require(url.length in 1..2048 && url.none { it.isWhitespace() || it.code < 32 })
        require(
            uri.scheme == "https" &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null &&
                uri.rawUserInfo == null &&
                !uri.rawAuthority.orEmpty().contains('@') &&
                uri.fragment == null &&
                uri.rawFragment == null &&
                uri.port in listOf(-1, 443),
        )
    } catch (_: Exception) {
        throw GradleException("Update inputs require HTTPS and a base64 SPKI public EC P-256 key.")
    }
}

fun validateUpdatePublicKey(publicKey: String): String = try {
    require(publicKey.length in 1..1024 && publicKey.none { it.isWhitespace() || it.code < 32 })
    val key = KeyFactory.getInstance("EC").generatePublic(
        X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)),
    ) as ECPublicKey
    val curve = AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)
    require(
        key.params.curve == curve.curve &&
            key.params.generator == curve.generator &&
            key.params.order == curve.order &&
            key.params.cofactor == curve.cofactor,
    )
    Base64.getEncoder().encodeToString(key.encoded)
} catch (_: Exception) {
    throw GradleException("Update inputs require HTTPS and a base64 SPKI public EC P-256 key.")
}

// Trava: o Salão em Dia nunca assina com a pasta de chaves do Barber Flow. Compara só as letras
// (sem maiúsculas, espaço, hífen ou ponto: "Barber-Flow", "barber flow" e "BARBERFLOW" caem
// todos) e, se não der para resolver o caminho real, recusa (falha fechada).
fun isBarberFlowPath(raw: String, resolved: java.io.File): Boolean {
    fun letters(value: String) = value.lowercase().filter { it in 'a'..'z' }
    val canonical = try {
        resolved.canonicalPath
    } catch (_: Exception) {
        return true
    }
    return listOf(raw, resolved.absolutePath, canonical).any { letters(it).contains("barberflow") }
}
val barberFlowKeysMessage =
    "Esta pasta é do Barber Flow. O Salão em Dia tem chaves próprias em Documents\\SalaoEmDia-Licencas; nunca assine o Salão em Dia com a chave do Barber Flow."

val releaseDir: java.io.File? = providers.environmentVariable("SALAO_EM_DIA_RELEASE_DIR").orNull
    ?.takeIf { it.isNotBlank() }
    ?.let { raw ->
        val dir = file(raw)
        if (isBarberFlowPath(raw, dir)) throw GradleException(barberFlowKeysMessage)
        dir
    }
val releaseProps: java.io.File? = releaseDir?.resolve("keystore.properties")?.takeIf { it.isFile }
val releaseStoreFile: java.io.File? = releaseProps?.let { props ->
    val storeFileRaw = Properties().apply { props.inputStream().use { load(it) } }
        .getProperty("storeFile", "release.keystore")
    val store = releaseDir!!.resolve(storeFileRaw)
    if (isBarberFlowPath(storeFileRaw, store)) throw GradleException(barberFlowKeysMessage)
    store
}
val hasReleaseSigning = releaseStoreFile?.isFile == true
val wantsReleaseBuild = gradle.startParameter.taskNames.any { task ->
    val name = task.substringAfterLast(':').lowercase()
    (name.startsWith("assemble") || name.startsWith("bundle") || name.startsWith("package")) && name.contains("release")
}
if (wantsReleaseBuild && !hasReleaseSigning) {
    throw GradleException("Para gerar o APK de venda, defina SALAO_EM_DIA_RELEASE_DIR com a pasta que tem release.keystore e keystore.properties.")
}

val envUpdateManifestUrl = publicBuildValue("SALAO_EM_DIA_UPDATE_MANIFEST_URL")
val envUpdatePublicKey = publicBuildValue("SALAO_EM_DIA_UPDATE_PUBLIC_KEY")

// Debug nunca lê chave-atualizacao.pub de SALAO_EM_DIA_RELEASE_DIR: fica vazio (NotConfigured),
// salvo quando SALAO_EM_DIA_UPDATE_PUBLIC_KEY for definida explicitamente. Na distribuição Play
// o autoatualizador fica desligado e as entradas são sempre vazias nos dois buildTypes.
val debugUpdatePublicKey: String = if (!playBuild && envUpdatePublicKey.isNotEmpty()) {
    validateUpdatePublicKey(envUpdatePublicKey)
} else {
    ""
}
val debugUpdateManifestUrl: String = if (!playBuild && debugUpdatePublicKey.isNotEmpty()) {
    envUpdateManifestUrl.ifEmpty { defaultUpdateManifestUrl }.also { validateUpdateManifestUrl(it) }
} else {
    ""
}

// Release (APK) usa a URL padrão fixa (sobrescrevível por SALAO_EM_DIA_UPDATE_MANIFEST_URL) e lê somente
// chave-atualizacao.pub de SALAO_EM_DIA_RELEASE_DIR (ou cai para SALAO_EM_DIA_UPDATE_PUBLIC_KEY).
// Na distribuição Play fica vazio e a trava da chave de atualização não se aplica.
val releaseUpdateManifestUrl: String = if (playBuild) {
    ""
} else {
    envUpdateManifestUrl.ifEmpty { defaultUpdateManifestUrl }.also { validateUpdateManifestUrl(it) }
}

val releaseUpdatePubFile: java.io.File? = if (playBuild) {
    null
} else {
    releaseDir?.resolve("chave-atualizacao.pub")?.takeIf { it.isFile }
}
val releaseUpdatePublicKeyRaw: String = when {
    playBuild -> ""
    releaseUpdatePubFile != null -> {
        if (releaseUpdatePubFile.length() > 4096L) {
            throw GradleException("Update inputs require HTTPS and a base64 SPKI public EC P-256 key.")
        }
        releaseUpdatePubFile.readText(Charsets.UTF_8).trimStart('\uFEFF').trim()
    }
    envUpdatePublicKey.isNotEmpty() -> envUpdatePublicKey
    else -> ""
}
val releaseUpdatePublicKey: String = if (releaseUpdatePublicKeyRaw.isNotEmpty()) {
    validateUpdatePublicKey(releaseUpdatePublicKeyRaw)
} else {
    ""
}
if (!playBuild && wantsReleaseBuild && releaseUpdatePublicKey.isEmpty()) {
    throw GradleException("Para gerar o APK de venda, crie a chave de atualização (atualizacao-chaves) na pasta SALAO_EM_DIA_RELEASE_DIR.")
}

android {
    namespace = "com.barberflow.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.salaoemdia.app"
        minSdk = 26
        targetSdk = if (playBuild) 36 else 35
        versionCode = 39
        versionName = "0.5.33"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "LICENSE_KEYS_JSON", javaLiteral(publicLicenseKeys))
        // Modo "robô ligado" (serviço em primeiro plano, ADR-0011): reforço removível. A versão da Play Store
        // sai com false; o robô (aviso, vigia, religar) funciona igual sem ele. Um só ponto de uso: KeepAlive.
        if (playBuild) {
            buildConfigField("boolean", "KEEP_ALIVE_FGS", "false")
            buildConfigField("boolean", "PLAY_DISTRIBUTION", "true")
            buildConfigField("boolean", "SELF_UPDATE_ENABLED", "false")
            buildConfigField("boolean", "DIRECT_BATTERY_EXEMPTION", "false")
        } else {
            buildConfigField("boolean", "KEEP_ALIVE_FGS", "true")
            buildConfigField("boolean", "PLAY_DISTRIBUTION", "false")
            buildConfigField("boolean", "SELF_UPDATE_ENABLED", "true")
            buildConfigField("boolean", "DIRECT_BATTERY_EXEMPTION", "true")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    if (hasReleaseSigning) {
        val props = Properties().apply { releaseProps!!.inputStream().use { load(it) } }
        signingConfigs {
            create("release") {
                storeFile = releaseDir!!.resolve(props.getProperty("storeFile", "release.keystore"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug {
            buildConfigField("String", "UPDATE_MANIFEST_URL", javaLiteral(debugUpdateManifestUrl))
            buildConfigField("String", "UPDATE_PUBLIC_KEY", javaLiteral(debugUpdatePublicKey))
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
            buildConfigField("String", "UPDATE_MANIFEST_URL", javaLiteral(releaseUpdateManifestUrl))
            buildConfigField("String", "UPDATE_PUBLIC_KEY", javaLiteral(releaseUpdatePublicKey))
        }
    }
    if (playBuild) {
        sourceSets.getByName("debug").manifest.srcFile("src/play/AndroidManifest.xml")
        sourceSets.getByName("release").manifest.srcFile("src/play/AndroidManifest.xml")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    // Na versão Play o RoboLigadoService sai do manifesto e nunca é iniciado (KEEP_ALIVE_FGS = false, só KeepAlive
    // o liga): o aviso de startForeground sem foregroundServiceType é sobre um serviço que não existe ali.
    if (playBuild) lint { disable += "ForegroundServiceType" }
}

// O pacote da Play sai com outro nome (android-app-play-release.aab/.apk): assim ele nunca se passa pelo APK de venda
// (android-app-release.apk) na receita de release nem no manifesto de atualização dos clientes.
if (playBuild) base { archivesName.set("android-app-play") }

// Teste que trava não pode mais consumir o CI inteiro em silêncio: no CI (Linux) a tarefa travou 30 min sem
// imprimir nada. Nome de cada teste ao começar/terminar + teto de 15 min + log de download do Robolectric.
tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(15))
    // O worker de teste vem com 512 MB por padrão e cada teste Robolectric de sandbox novo (FreshSandboxRunner) deixa
    // classes carregadas: perto do fim da suíte o heap fica 99% cheio e o GC roda sem parar (1.337 coletas completas
    // vistas no jstack), o teste "trava" até o teto de 15 min. 1 GB dá folga sem mudar nenhum teste.
    // 16/12/2026 23h: com 779 testes, 1 GB também encheu no CI (OutOfMemoryError + estouro dos 15 min). Um JVM
    // novo a cada 50 classes devolve a memória das sandboxes antigas; 2 GB dá folga dentro de cada lote.
    // 17/12/2026: com 1.228 testes, o UpdateInstallerTest (que sobe várias versões de Android numa classe só) estourou
    // os 2 GB no CI e no PC, sempre perto do fim de um lote. Lote de 25 classes reduz o acúmulo sem subir o pico de RAM.
    maxHeapSize = "2g"
    // 19/12/2026: o runner do CI (16 GB) chegou a 1 GB livre e caiu sem log aos ~14 min. Cada JVM de teste so
    // devolve memoria ao morrer; com lote menor o heap de cada uma cresce menos antes de ser trocada.
    forkEvery = 12
    // 18/12/2026: no CI (4 núcleos, 16 GB) a suíte serial chegou perto do teto de 15 min. Dois processos de teste em
    // paralelo, só no CI (no PC continua um, para não travar a máquina). Medido no Barber Flow: 17m43 -> 11m32.
    if (System.getenv("CI") == "true") maxParallelForks = 2
    systemProperty("robolectric.logging.enabled", "true")
    // DistributionFlagsTest confere as flags compiladas contra a distribuição desta chamada (apk ou play).
    systemProperty("salaoemdia.distribuicao", distribuicao)
    testLogging {
        events("started", "passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = System.getenv("CI") == "true"
    }
}

dependencies {
    implementation(project(":licensing-core"))
    implementation("com.google.dagger:hilt-android:2.52")
    ksp("com.google.dagger:hilt-compiler:2.52")
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation(project(":license-tool"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
