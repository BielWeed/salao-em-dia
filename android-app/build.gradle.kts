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
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
val releaseSigningProps: Properties? = releaseProps?.let { props ->
    Properties().apply { props.inputStream().use { load(it) } }
}
val releaseStoreFile: java.io.File? = releaseSigningProps?.let { props ->
    val storeFileRaw = props.getProperty("storeFile", "release.keystore")
    val store = releaseDir!!.resolve(storeFileRaw)
    if (isBarberFlowPath(storeFileRaw, store)) throw GradleException(barberFlowKeysMessage)
    store
}
val releaseMissingSigningKeys: List<String> = releaseSigningProps?.let { props ->
    listOf("storePassword", "keyAlias", "keyPassword")
        .filter { props.getProperty(it).isNullOrBlank() }
}.orEmpty()
val hasReleaseSigning = releaseStoreFile?.isFile == true
val canConfigureReleaseSigning = hasReleaseSigning && releaseMissingSigningKeys.isEmpty()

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
val androidProjectPath = project.path
// Exige assinatura/chave de atualizacao apenas em tarefas de empacotamento, assinatura, instalacao ou publicacao
// release (libera lintVitalRelease/lintRelease/compileRelease* sem keystore). Mantem buildTypes.release protegido por
// canConfigureReleaseSigning.
val releaseVariantTaskPattern = Regex(
    "^(?:" +
        "(?:assemble|bundle|package|install|publish|sign|validateSigning|finalize)(?:[A-Z][A-Za-z0-9_]*)?Release(?:Bundle|UniversalApk|Apks?|ListingFile)?|" +
        "(?:makeApkFromBundleFor|extractApksFor)(?:[A-Z][A-Za-z0-9_]*)?Release|" +
        "(?:create|produce)(?:[A-Z][A-Za-z0-9_]*)?Release(?:Apk|Bundle)(?:Ide)?ListingFile(?:Redirect)?" +
        ")$",
)
gradle.taskGraph.whenReady {
    val hasReleaseTask = allTasks.any { task ->
        task.project.path == androidProjectPath &&
            task.name != "uninstallRelease" &&
            !task.name.startsWith("clean") &&
            releaseVariantTaskPattern.containsMatchIn(task.name)
    }
    if (hasReleaseTask) {
        if (!hasReleaseSigning) {
            throw GradleException("Para gerar o APK de venda, defina SALAO_EM_DIA_RELEASE_DIR com a pasta que tem release.keystore e keystore.properties.")
        }
        if (releaseMissingSigningKeys.isNotEmpty()) {
            throw GradleException(
                "keystore.properties está sem o(s) campo(s) obrigatório(s): ${releaseMissingSigningKeys.joinToString(", ")}.",
            )
        }
        if (!playBuild && releaseUpdatePublicKey.isEmpty()) {
            throw GradleException("Para gerar o APK de venda, crie a chave de atualização (atualizacao-chaves) na pasta SALAO_EM_DIA_RELEASE_DIR.")
        }
    }
}

android {
    namespace = "com.barberflow.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.salaoemdia.app"
        minSdk = 26
        targetSdk = if (playBuild) 36 else 35
        versionCode = 126
        versionName = "0.5.122"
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
    if (canConfigureReleaseSigning) {
        val props = releaseSigningProps!!
        signingConfigs {
            create("release") {
                storeFile = releaseStoreFile!!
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
            if (canConfigureReleaseSigning) signingConfig = signingConfigs.getByName("release")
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

// Fatiamento da suite (ver a tarefa Test abaixo): a fatia de uma classe depende so da familia de NIVEL SUPERIOR
// (o "$..." de classe interna e cortado), entao uma classe e as internas dela caem sempre na mesma fatia.
// Fallback deterministico para classes fora do mapa LPT (ex.: sem @Test).
fun fatiaDaClasse(arquivoClass: String, fatias: Int): Int {
    val nome = arquivoClass.removeSuffix(".class").replace('/', '.').substringBefore('$')
    val resumo = MessageDigest.getInstance("MD5").digest(nome.toByteArray(Charsets.UTF_8))
    return BigInteger(1, resumo).mod(BigInteger.valueOf(fatias.toLong())).toInt()
}

// Classes de teste com @GraphicsMode(NATIVE) (Robolectric desenha de verdade): o desenho nativo gasta memoria FORA do heap,
// que o maxHeapSize nao segura (ver a tarefa Test). Detecta lendo o bytecode ja compilado (a anotacao e o valor NATIVE no
// atributo RuntimeVisibleAnnotations), nao o texto do fonte: acha a anotacao escrita de qualquer jeito (import, nome
// completo) mas SO a que esta na CLASSE (e a herdada de uma superclasse da suite). Anotacao em METODO e o
// robolectric.properties nao entram: uma classe que so tenha @GraphicsMode(NATIVE) num metodo cai no grupo "comum", numa
// fatia comum, e o pico de memoria do desenho nativo pode voltar (o que o grupo existe para evitar). Anote a CLASSE.
// O mesmo leitor extrai access_flags e metodos @Test de nivel superior (herdados ate 64 saltos) para o LPT deterministico.
val ANOTACAO_GRAPHICS_MODE = "Lorg/robolectric/annotation/GraphicsMode;"
val ANOTACAO_TEST = "Lorg/junit/Test;"
val CLASS_FLAG_INTERFACE = 0x0200
val CLASS_FLAG_ABSTRACT = 0x0400
val METHOD_FLAG_PUBLIC = 0x0001
val METHOD_FLAG_STATIC = 0x0008
val METHOD_FLAG_BRIDGE = 0x0040
val METHOD_FLAG_SYNTHETIC = 0x1000

class InfoAnotacao(val tipo: String?, val nativa: Boolean)

class InfoClasse(
    val nome: String,
    val superclasse: String?,
    val abstrata: Boolean,
    val nativaDireta: Boolean,
    val metodosTeste: Set<String>,
)

class AnaliseSuite(val nativas: Set<String>, val mapaDeFatias: Map<String, Int>)

fun lerValorDeAnotacao(d: DataInputStream, utf8: Array<String?>, naGraphicsMode: Boolean): Boolean =
    when (d.readUnsignedByte().toChar()) {
        // enum_const_value tem 2 u2 (tipo e nome): os dois se leem SEMPRE, senao o && pula o segundo e desalinha o resto.
        'e' -> { d.readUnsignedShort(); val valor = utf8[d.readUnsignedShort()]; naGraphicsMode && valor == "NATIVE" }
        '@' -> { lerAnotacao(d, utf8); false }
        '[' -> { repeat(d.readUnsignedShort()) { lerValorDeAnotacao(d, utf8, false) }; false }
        else -> { d.skipBytes(2); false }
    }

fun lerAnotacao(d: DataInputStream, utf8: Array<String?>): InfoAnotacao {
    val tipo = utf8[d.readUnsignedShort()]
    var nativa = false
    repeat(d.readUnsignedShort()) {
        d.readUnsignedShort()
        if (lerValorDeAnotacao(d, utf8, tipo == ANOTACAO_GRAPHICS_MODE)) nativa = true
    }
    return InfoAnotacao(tipo, nativa)
}

fun lerClasse(bytes: ByteArray): InfoClasse {
    val d = DataInputStream(ByteArrayInputStream(bytes))
    d.skipBytes(8)
    val n = d.readUnsignedShort()
    val utf8 = arrayOfNulls<String>(n)
    val classe = IntArray(n)
    var i = 1
    while (i < n) {
        when (val tag = d.readUnsignedByte()) {
            1 -> utf8[i] = d.readUTF()
            7 -> classe[i] = d.readUnsignedShort()
            8, 16, 19, 20 -> d.skipBytes(2)
            3, 4, 9, 10, 11, 12, 17, 18 -> d.skipBytes(4)
            15 -> d.skipBytes(3)
            5, 6 -> { d.skipBytes(8); i++ }
            else -> throw GradleException("Constante $tag desconhecida num .class de teste")
        }
        i++
    }
    val accessFlags = d.readUnsignedShort()
    val abstrata = (accessFlags and (CLASS_FLAG_ABSTRACT or CLASS_FLAG_INTERFACE)) != 0
    val esta = utf8[classe[d.readUnsignedShort()]]!!
    val superIndice = d.readUnsignedShort()
    val superclasse = if (superIndice == 0) null else utf8[classe[superIndice]]
    d.skipBytes(2 * d.readUnsignedShort())
    // Campos: os atributos deles nao entram na deteccao de @GraphicsMode nem de @Test.
    repeat(d.readUnsignedShort()) {
        d.skipBytes(6)
        repeat(d.readUnsignedShort()) { d.skipBytes(2); d.skipBytes(d.readInt()) }
    }
    // Metodos: le apenas @Test de nivel superior em RuntimeVisibleAnnotations (metodo @GraphicsMode continua ignorado).
    val metodosTeste = LinkedHashSet<String>()
    repeat(d.readUnsignedShort()) {
        val methodFlags = d.readUnsignedShort()
        val methodName = utf8[d.readUnsignedShort()]
        val methodDesc = utf8[d.readUnsignedShort()]
        var temTest = false
        repeat(d.readUnsignedShort()) {
            val nomeAtributo = utf8[d.readUnsignedShort()]
            val tamanho = d.readInt()
            if (nomeAtributo == "RuntimeVisibleAnnotations") {
                repeat(d.readUnsignedShort()) {
                    if (lerAnotacao(d, utf8).tipo == ANOTACAO_TEST) temTest = true
                }
            } else {
                d.skipBytes(tamanho)
            }
        }
        val elegivel = (methodFlags and METHOD_FLAG_PUBLIC) != 0 &&
            (methodFlags and (METHOD_FLAG_STATIC or METHOD_FLAG_BRIDGE or METHOD_FLAG_SYNTHETIC)) == 0
        if (temTest && elegivel && methodName != null && methodDesc != null) {
            metodosTeste.add("$methodName$methodDesc")
        }
    }
    var nativa = false
    repeat(d.readUnsignedShort()) {
        val nomeAtributo = utf8[d.readUnsignedShort()]
        val tamanho = d.readInt()
        if (nomeAtributo == "RuntimeVisibleAnnotations") {
            repeat(d.readUnsignedShort()) { if (lerAnotacao(d, utf8).nativa) nativa = true }
        } else {
            d.skipBytes(tamanho)
        }
    }
    return InfoClasse(esta, superclasse, abstrata, nativa, metodosTeste)
}

fun lerClassesDaSuite(raizes: Iterable<File>): List<InfoClasse> =
    raizes.filter { it.isDirectory }.flatMap { raiz ->
        raiz.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.map { lerClasse(it.readBytes()) }.toList()
    }

// Nomes (com ponto) das classes de NIVEL SUPERIOR que sao nativas: a propria classe, uma interna dela ou uma subclasse
// de classe nativa. A familia inteira (a de fora e as internas) fica no mesmo grupo, como no fatiamento.
fun familiasNativas(infos: Collection<InfoClasse>): Set<String> {
    val porNome = infos.associateBy { it.nome }
    fun nativa(inicio: InfoClasse): Boolean {
        var c: InfoClasse? = inicio
        var voltas = 0
        while (c != null && voltas++ < 64) {
            if (c.nativaDireta) return true
            c = c.superclasse?.let { porNome[it] }
        }
        return false
    }
    return porNome.values.filter { nativa(it) }.map { it.nome.replace('/', '.').substringBefore('$') }.toSet()
}

// Rebalanceamento LPT (Longest Processing Time first) deterministico por familia de nivel superior dentro do grupo
// ("nativo", "comum" ou "todos"): propaga @Test herdados ate 64 saltos, soma apenas classes concretas, ordena por
// (-peso, familia) e atribui cada familia a fatia com menor carga acumulada (desempate pelo menor indice).
fun mapaDeFatias(infos: Collection<InfoClasse>, nativas: Set<String>, grupo: String, fatias: Int): Map<String, Int> {
    require(fatias >= 1) { "fatias deve ser >= 1, recebido: $fatias" }
    val porNome = infos.associateBy { it.nome }
    val cacheTestes = HashMap<String, Set<String>>()
    fun metodosTesteEfetivos(inicio: InfoClasse): Set<String> {
        cacheTestes[inicio.nome]?.let { return it }
        val resultado = LinkedHashSet<String>()
        var c: InfoClasse? = inicio
        var voltas = 0
        while (voltas++ < 64) {
            val atual = c ?: break
            resultado.addAll(atual.metodosTeste)
            c = atual.superclasse?.let { porNome[it] }
        }
        cacheTestes[inicio.nome] = resultado
        return resultado
    }
    val pesosPorFamilia = HashMap<String, Int>()
    for (info in porNome.values) {
        if (info.abstrata) continue
        val familia = info.nome.replace('/', '.').substringBefore('$')
        val noGrupo = when (grupo) {
            "nativo" -> familia in nativas
            "comum" -> familia !in nativas
            else -> true
        }
        if (!noGrupo) continue
        val qtd = metodosTesteEfetivos(info).size
        if (qtd > 0) {
            pesosPorFamilia[familia] = (pesosPorFamilia[familia] ?: 0) + qtd
        }
    }
    val cargas = LongArray(fatias)
    val mapa = HashMap<String, Int>(pesosPorFamilia.size)
    val ordenadas = pesosPorFamilia.entries.sortedWith(
        compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key },
    )
    for ((familia, peso) in ordenadas) {
        var melhorFatia = 0
        var menorCarga = cargas[0]
        for (i in 1 until fatias) {
            if (cargas[i] < menorCarga) {
                menorCarga = cargas[i]
                melhorFatia = i
            }
        }
        mapa[familia] = melhorFatia
        cargas[melhorFatia] += peso.toLong()
    }
    return mapa
}

fun analisarSuite(raizes: Iterable<File>, grupo: String, fatias: Int): AnaliseSuite {
    val infos = lerClassesDaSuite(raizes)
    val nativas = familiasNativas(infos)
    return AnaliseSuite(nativas, mapaDeFatias(infos, nativas, grupo, fatias))
}

// Teste que trava não pode mais consumir o CI inteiro em silêncio: no CI (Linux) a tarefa travou 30 min sem
// imprimir nada. Nome de cada teste ao começar/terminar + teto de 25 min (alinhado aos 30 min do job android-tests) + log de download do Robolectric.
tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(25))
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
    // 22/12/2026: com 12 classes, um processo so passou de 8 GB (memoria fora do heap) e o runner caiu em 3 de 4 rodadas
    // da fatia 0. No CI o lote e menor; na maquina local fica como estava.
    forkEvery = if (System.getenv("CI") == "true") 4 else 12
    // 18/12/2026: no CI (4 núcleos, 16 GB) a suíte serial chegou perto do teto de 15 min. Dois processos de teste em
    // paralelo, só no CI (no PC continua um, para não travar a máquina). Medido no Barber Flow: 17m43 -> 11m32.
    if (System.getenv("CI") == "true") maxParallelForks = 2

    // 21/12/2026: com os ~3.000 testes (a tela Clientes trouxe ~1.500) o runner de 16 GB passou de 7,5 GB para 15,3 GB
    // usados em 3 minutos (0,7 GB livres) e caiu sem log no meio de ClientesAndBookingDefectsTest; sem a tela Clientes o
    // pico ja era 12,6 GB. A suite roda em N fatias, cada uma no seu runner: TEST_SHARDS=N e TEST_SHARD=i (0 a N-1).
    // Cada classe de teste de NIVEL SUPERIOR cai em exatamente uma fatia (LPT deterministico por @Test na familia do
    // grupo, com fallback MD5 modulo N para classes fora do mapa; "$..." das classes internas e cortado para ficarem
    // juntas). Sem as variaveis roda tudo, como sempre.
    // Dividir ao meio nao bastou (run do 7f5887e): as duas fatias foram a ~15 GB no mesmo minuto em que rodavam as 11
    // classes com @GraphicsMode(NATIVE) (desenho de verdade, memoria fora do heap que o maxHeapSize nao segura), uma
    // delas caiu com 98 MB livres. TEST_GRUPO separa essas classes: "nativo" roda so elas, um JVM por classe e um
    // processo por vez (forkEvery=1, maxParallelForks=1); "comum" roda todas as outras (e e o que se fatia). Sem
    // TEST_GRUPO, tudo junto como sempre. Os dois filtros se combinam (grupo E fatia).
    // A fatia ou o grupo que roda 0 testes FALHA (um check que nao testou nada tem cara de verde) e escreve a lista de
    // classes que rodou em build/test-shard/, que o CI confere (fatias 0..N-1 do grupo comum + as do nativo, sem repeticao).
    val fatiaTexto = System.getenv("TEST_SHARD")?.trim().orEmpty()
    val fatiasTexto = System.getenv("TEST_SHARDS")?.trim().orEmpty()
    val grupoTexto = System.getenv("TEST_GRUPO")?.trim().orEmpty()
    if (grupoTexto !in setOf("", "nativo", "comum")) {
        throw GradleException("TEST_GRUPO=\"$grupoTexto\" invalido: use \"nativo\", \"comum\" ou deixe vazio (tudo).")
    }
    val fatiado = fatiaTexto.isNotEmpty() || fatiasTexto.isNotEmpty()
    if (fatiado || grupoTexto.isNotEmpty()) {
        val fatia = if (fatiado) fatiaTexto.toIntOrNull() else 0
        val fatias = if (fatiado) fatiasTexto.toIntOrNull() else 1
        if (fatia == null || fatias == null || fatias < 1 || fatia !in 0 until fatias) {
            throw GradleException(
                "TEST_SHARD=\"$fatiaTexto\" e TEST_SHARDS=\"$fatiasTexto\" invalidos: use os dois, inteiros, com 0 <= TEST_SHARD < TEST_SHARDS."
            )
        }
        val grupo = grupoTexto.ifEmpty { "todos" }
        if (grupo == "nativo") {
            // Um JVM novo por classe e um so por vez: o que o desenho nativo pega fora do heap volta ao sistema a cada
            // classe. Cada classe leva ~10 a 135 s e o grupo tem ~170 testes: teto proprio de 35 min (so protege de travar; em maquina lenta do GitHub ja passou de 25).
            forkEvery = 1
            maxParallelForks = 1
            timeout.set(Duration.ofMinutes(35))
        }
        // Sem isto a segunda fatia rodada na mesma maquina seria dada como UP-TO-DATE (o filtro por funcao nao e entrada).
        inputs.property("fatiaDeTestes", "$grupo/$fatia/$fatias")
        // Lido do bytecode so quando o filtro roda (depois da compilacao), e so se houver grupo ou mais de uma fatia.
        val analise = lazy { analisarSuite(testClassesDirs.files, grupo, fatias) }
        include { arquivo ->
            if (arquivo.isDirectory || !arquivo.name.endsWith(".class")) {
                true
            } else {
                val caminho = arquivo.relativePath.pathString
                val familia = caminho.removeSuffix(".class").replace('/', '.').substringBefore('$')
                val precisaGrupo = grupo != "todos"
                val grupoCerto = when (grupo) {
                    "nativo" -> familia in analise.value.nativas
                    "comum" -> familia !in analise.value.nativas
                    else -> true
                }
                val fatiaDaFamilia = if (fatias > 1 || precisaGrupo) {
                    analise.value.mapaDeFatias[familia] ?: fatiaDaClasse(caminho, fatias)
                } else {
                    0
                }
                grupoCerto && fatiaDaFamilia == fatia
            }
        }
        val executadas = ConcurrentHashMap<String, AtomicInteger>()
        addTestListener(object : TestListener {
            override fun beforeSuite(suite: TestDescriptor) {}
            override fun afterSuite(suite: TestDescriptor, result: TestResult) {}
            override fun beforeTest(testDescriptor: TestDescriptor) {}
            override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
                val classe = testDescriptor.className ?: return
                if (result.resultType == TestResult.ResultType.SKIPPED) return
                executadas.computeIfAbsent(classe.substringBefore('$')) { AtomicInteger() }.incrementAndGet()
            }
        })
        val lista = project.layout.buildDirectory.file("test-shard/$name-$grupo-fatia-$fatia-de-$fatias.txt")
        doLast {
            val testes = executadas.values.sumOf { it.get() }
            val arquivo = lista.get().asFile
            arquivo.parentFile.mkdirs()
            arquivo.writeText(
                "grupo=$grupo fatia=$fatia de=$fatias classes=${executadas.size} testes=$testes\n" +
                    executadas.keys.sorted().joinToString("") { "$it\n" }
            )
            logger.lifecycle("GRUPO $grupo, FATIA $fatia/$fatias: ${executadas.size} classes, $testes testes (lista em $arquivo)")
            if (analise.isInitialized()) logger.lifecycle("Classes de desenho nativo detectadas na suite: ${analise.value.nativas.size} ${analise.value.nativas.sorted()}")
            if (testes == 0) {
                throw GradleException("O grupo $grupo, fatia $fatia/$fatias, rodou 0 testes: nenhuma classe de teste caiu nele ou o filtro as tirou todas.")
            }
        }
    }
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
