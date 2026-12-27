package com.barberflow.app.messaging

import com.barberflow.app.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * O que o manifesto precisa declarar para o aviso, o vigia e o modo "robô ligado" (spec B e C) e a regra de ouro da
 * spec: NENHUM código além do KeepAlive depende de o serviço existir. Lê os arquivos-fonte; roda em qualquer máquina.
 */
class ManifestContractTest {
    private val moduleDir: File = listOf(File("."), File("android-app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
    private val manifest: String = File(moduleDir, "src/main/AndroidManifest.xml").readText()
    private val sources: List<File> = File(moduleDir, "src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test fun `manifest requests exactly the permissions the alert, the watchdog and the service need`() {
        for (permission in listOf(
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
        )) {
            assertTrue("falta $permission", manifest.contains("""<uses-permission android:name="$permission"/>"""))
        }
        assertFalse("alarme exato não é necessário (setAndAllowWhileIdle)", manifest.contains("SCHEDULE_EXACT_ALARM"))
        assertFalse(manifest.contains("USE_EXACT_ALARM"))
    }

    @Test fun `manifest declares WAKE_LOCK for replies while the screen is off`() {
        assertTrue(
            "falta android.permission.WAKE_LOCK",
            manifest.contains("""<uses-permission android:name="android.permission.WAKE_LOCK"/>"""),
        )
    }

    @Test fun `RoboLigadoService is a private specialUse foreground service in the same process with the approved subtype`() {
        val service = Regex("""<service android:name="\.messaging\.RoboLigadoService"[^>]*>.*?</service>""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)?.value ?: error("RoboLigadoService não está no manifesto")
        assertTrue(service.contains("""android:exported="false""""))
        assertTrue(service.contains("""android:foregroundServiceType="specialUse""""))
        assertFalse("mesmo processo", service.contains("android:process"))
        assertTrue(
            service.contains(
                """<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Mantém o atendimento automático do WhatsApp Business do salão"/>""",
            ),
        )
    }

    @Test fun `watchdog receiver is private and listens only to boot, package replaced and clock change`() {
        val receiver = Regex("""<receiver android:name="\.messaging\.RobotWatchdogReceiver"[^>]*>.*?</receiver>""", RegexOption.DOT_MATCHES_ALL)
            .find(manifest)?.value ?: error("RobotWatchdogReceiver não está no manifesto")
        assertTrue(receiver.contains("""android:exported="false""""))
        assertTrue(receiver.contains("android.intent.action.BOOT_COMPLETED"))
        assertTrue(receiver.contains("android.intent.action.MY_PACKAGE_REPLACED"))
        assertTrue(receiver.contains("android.intent.action.TIME_SET"))
        assertFalse("o alarme é explícito, sem filtro", receiver.contains(RobotWatchdog.ACTION_TICK))
    }

    @Test fun `the build flag exists and defaults to on`() {
        val gradle = File(moduleDir, "build.gradle.kts").readText()
        assertFalse("decisão: distribuição via propriedade -Pdistribuicao, sem productFlavors", gradle.contains("productFlavors"))
        assertTrue(
            "bloco de distribuição por propriedade ausente",
            gradle.contains("""val distribuicao = providers.gradleProperty("distribuicao").orElse("apk").get()"""),
        )
        assertTrue(gradle.contains("""val playBuild = distribuicao == "play""""))
        assertTrue(gradle.contains("""targetSdk = if (playBuild) 36 else 35"""))

        val flagsBlock = Regex(
            """if \(playBuild\) \{([^{}]*KEEP_ALIVE_FGS[^{}]*)\} else \{([^{}]*KEEP_ALIVE_FGS[^{}]*)\}""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(gradle) ?: error("bloco if (playBuild) { ... } else { ... } de BuildConfig não encontrado")
        val playBranch = flagsBlock.groupValues[1]
        val apkBranch = flagsBlock.groupValues[2]

        assertTrue(playBranch.contains("""buildConfigField("boolean", "KEEP_ALIVE_FGS", "false")"""))
        assertTrue(playBranch.contains("""buildConfigField("boolean", "PLAY_DISTRIBUTION", "true")"""))
        assertTrue(playBranch.contains("""buildConfigField("boolean", "SELF_UPDATE_ENABLED", "false")"""))
        assertTrue(playBranch.contains("""buildConfigField("boolean", "DIRECT_BATTERY_EXEMPTION", "false")"""))

        assertTrue(apkBranch.contains("""buildConfigField("boolean", "KEEP_ALIVE_FGS", "true")"""))
        assertTrue(apkBranch.contains("""buildConfigField("boolean", "PLAY_DISTRIBUTION", "false")"""))
        assertTrue(apkBranch.contains("""buildConfigField("boolean", "SELF_UPDATE_ENABLED", "true")"""))
        assertTrue(apkBranch.contains("""buildConfigField("boolean", "DIRECT_BATTERY_EXEMPTION", "true")"""))

        assertTrue(gradle.contains("""sourceSets.getByName("debug").manifest.srcFile("src/play/AndroidManifest.xml")"""))
        assertTrue(gradle.contains("""sourceSets.getByName("release").manifest.srcFile("src/play/AndroidManifest.xml")"""))
        assertFalse("src/debug/AndroidManifest.xml conflitaria com o overlay play", File(moduleDir, "src/debug/AndroidManifest.xml").exists())
        assertFalse("src/release/AndroidManifest.xml conflitaria com o overlay play", File(moduleDir, "src/release/AndroidManifest.xml").exists())
    }

    @Test fun `play manifest overlay removes every prohibited permission and component using exact main manifest names`() {
        val playManifestFile = File(moduleDir, "src/play/AndroidManifest.xml")
        assertTrue("falta android-app/src/play/AndroidManifest.xml", playManifestFile.isFile)

        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val mainDoc = factory.newDocumentBuilder().parse(File(moduleDir, "src/main/AndroidManifest.xml"))
        val playDoc = factory.newDocumentBuilder().parse(playManifestFile)

        fun elements(doc: Document, tag: String): List<Element> {
            val nodes = doc.getElementsByTagName(tag)
            return (0 until nodes.length).map { nodes.item(it) as Element }
        }
        fun Element.androidName(): String = getAttributeNS(ANDROID_NS, "name")
        fun Element.toolsNode(): String = getAttributeNS(TOOLS_NS, "node")

        val mainPermissions = elements(mainDoc, "uses-permission").map { it.androidName() }.toSet()
        val playRemovedPermissions = elements(playDoc, "uses-permission")
            .filter { it.toolsNode() == "remove" }
            .map { it.androidName() }
            .toSet()

        val expectedRemovedPermissions = setOf(
            "android.permission.INTERNET",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
        )
        for (permission in expectedRemovedPermissions) {
            assertTrue("permissão $permission não existe no manifesto principal", permission in mainPermissions)
            assertTrue(
                """src/play/AndroidManifest.xml deve remover $permission com tools:node="remove"""",
                permission in playRemovedPermissions,
            )
        }
        assertEquals("src/play/AndroidManifest.xml só deve remover as permissões proibidas", expectedRemovedPermissions, playRemovedPermissions)

        val mainServices = elements(mainDoc, "service").map { it.androidName() }.toSet()
        val playServiceElements = elements(playDoc, "service")
        for (element in playServiceElements) {
            assertEquals("application", (element.parentNode as? Element)?.tagName)
        }
        val playRemovedServices = playServiceElements
            .filter { it.toolsNode() == "remove" }
            .map { it.androidName() }
            .toSet()
        val expectedRemovedServices = setOf(".messaging.RoboLigadoService")
        for (service in expectedRemovedServices) {
            assertTrue("serviço $service não existe no manifesto principal", service in mainServices)
            assertTrue(
                """src/play/AndroidManifest.xml deve remover $service com tools:node="remove"""",
                service in playRemovedServices,
            )
        }
        assertEquals("src/play/AndroidManifest.xml só deve remover o serviço proibido", expectedRemovedServices, playRemovedServices)

        val mainReceivers = elements(mainDoc, "receiver").map { it.androidName() }.toSet()
        val playReceiverElements = elements(playDoc, "receiver")
        for (element in playReceiverElements) {
            assertEquals("application", (element.parentNode as? Element)?.tagName)
        }
        val playRemovedReceivers = playReceiverElements
            .filter { it.toolsNode() == "remove" }
            .map { it.androidName() }
            .toSet()
        val expectedRemovedReceivers = setOf(
            ".update.UpdateInstallReceiver",
            ".update.UpdateCheckReceiver",
        )
        for (receiver in expectedRemovedReceivers) {
            assertTrue("receiver $receiver não existe no manifesto principal", receiver in mainReceivers)
            assertTrue(
                """src/play/AndroidManifest.xml deve remover $receiver com tools:node="remove"""",
                receiver in playRemovedReceivers,
            )
        }
        assertEquals("src/play/AndroidManifest.xml só deve remover os receivers proibidos", expectedRemovedReceivers, playRemovedReceivers)

        val playText = playManifestFile.readText()
        for (essential in listOf(
            "POST_NOTIFICATIONS",
            "RECEIVE_BOOT_COMPLETED",
            "WAKE_LOCK",
            "MainActivity",
            "WhatsAppNotificationService",
            "ReturnToRobotReceiver",
            "RobotWatchdogReceiver",
        )) {
            assertFalse("src/play/AndroidManifest.xml não pode tocar em $essential", essential in playText)
        }
    }

    @Test fun `only the self-updater talks to the network, so the play build can drop INTERNET`() {
        // A versão Play tira a permissão INTERNET (src/play/AndroidManifest.xml). Qualquer rede fora do pacote
        // update/ (que fica desligado na Play) quebraria lá com SecurityException.
        val network = Regex("""\b(?:HttpURLConnection|HttpsURLConnection|URLConnection|java\.net\.URL|openConnection|okhttp3|WebView)\b|\bURL\(|\bSocket\(""")
        val offenders = sources
            .filterNot { it.invariantSeparatorsPath.contains("/com/barberflow/app/update/") }
            .filter { network.containsMatchIn(it.readText()) }
            .map { it.name }
        assertEquals("só o pacote update/ pode usar rede", emptyList<String>(), offenders)
    }

    @Test fun `compiled distribution flags are mutually consistent`() {
        val expectedApkFeatures = !BuildConfig.PLAY_DISTRIBUTION
        assertEquals(expectedApkFeatures, BuildConfig.KEEP_ALIVE_FGS)
        assertEquals(expectedApkFeatures, BuildConfig.SELF_UPDATE_ENABLED)
        assertEquals(expectedApkFeatures, BuildConfig.DIRECT_BATTERY_EXEMPTION)
    }

    @Test fun `only KeepAlive and the service itself know the foreground service exists`() {
        assertTrue(sources.size > 50)
        val allowed = setOf("KeepAlive.kt", "RoboLigadoService.kt")
        val offenders = sources
            .filter { file -> file.name !in allowed }
            .filter { file -> file.readText().let { "RoboLigadoService" in it || "startForegroundService" in it } }
            .map { it.name }
        assertEquals("nenhum outro código pode depender do serviço", emptyList<String>(), offenders)
    }

    @Test fun `the build flag is only read inside KeepAlive`() {
        val flagReaders = sources.filter { "KEEP_ALIVE_FGS" in it.readText() }.map { it.name }
        assertEquals(listOf("KeepAlive.kt"), flagReaders)
    }

    @Test fun `manifest asks to read contacts and never to write them`() {
        val principal = """<uses-permission android:name="android.permission.READ_CONTACTS"/>"""
        assertEquals("READ_CONTACTS declarada uma vez só", 1, Regex(Regex.escape(principal)).findAll(manifest).count())
        // Nenhuma outra permissão de contatos, em nenhum manifesto do módulo: escrever contato nunca é necessário.
        val manifestos = File(moduleDir, "src").walkTopDown().filter { it.name == "AndroidManifest.xml" }.toList()
        assertTrue(manifestos.size >= 2)
        val permissoesDeContatos = manifestos
            .flatMap { Regex("""android\.permission\.\w*CONTACTS\w*""").findAll(it.readText()).map { m -> m.value }.toList() }
            .toSet()
        assertEquals("só a leitura dos contatos", setOf("android.permission.READ_CONTACTS"), permissoesDeContatos)
        assertFalse(manifest.contains("WRITE_CONTACTS"))
        // A Play pede a permissão de contatos declarada: o overlay da Play não pode removê-la.
        val play = File(moduleDir, "src/play/AndroidManifest.xml").readText()
        assertFalse("a variante play NÃO remove READ_CONTACTS", play.contains("CONTACTS"))
    }

    @Test fun `MainActivity declares adjustResize so imePadding works on Android 8 to 10`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(File(moduleDir, "src/main/AndroidManifest.xml"))
        val activities = doc.getElementsByTagName("activity")
        val main = (0 until activities.length)
            .map { activities.item(it) as Element }
            .firstOrNull { it.getAttributeNS(ANDROID_NS, "name") == ".MainActivity" }
            ?: error("MainActivity não está no manifesto")
        assertEquals(
            "sem adjustResize no manifesto o Android 8-10 entrega WindowInsets.ime = 0 ao Compose",
            "adjustResize",
            main.getAttributeNS(ANDROID_NS, "windowSoftInputMode"),
        )
    }

    @Test fun `manifest disables backups, D2D transfer and cleartext traffic with explicit XML configs`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val manifestDoc = factory.newDocumentBuilder().parse(File(moduleDir, "src/main/AndroidManifest.xml"))
        val app = manifestDoc.getElementsByTagName("application").item(0) as Element
        assertEquals("false", app.getAttributeNS(ANDROID_NS, "allowBackup"))
        assertEquals("false", app.getAttributeNS(ANDROID_NS, "fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", app.getAttributeNS(ANDROID_NS, "dataExtractionRules"))
        assertEquals("31", app.getAttributeNS(TOOLS_NS, "targetApi"))
        assertEquals("@xml/network_security_config", app.getAttributeNS(ANDROID_NS, "networkSecurityConfig"))

        val dataRulesFile = File(moduleDir, "src/main/res/xml/data_extraction_rules.xml")
        assertTrue("falta data_extraction_rules.xml", dataRulesFile.isFile)
        val dataRulesDoc = factory.newDocumentBuilder().parse(dataRulesFile)
        val expectedDomains = setOf("root", "file", "database", "sharedpref", "external")
        for (sectionName in listOf("cloud-backup", "device-transfer")) {
            val section = dataRulesDoc.getElementsByTagName(sectionName).item(0) as? Element
                ?: error("seção <$sectionName> ausente em data_extraction_rules.xml")
            val excludes = section.getElementsByTagName("exclude")
            val excludeElements = (0 until excludes.length).map { excludes.item(it) as Element }
            val excludedDomains = excludeElements.map { it.getAttribute("domain") }.toSet()
            assertEquals("domínios excluídos em <$sectionName>", expectedDomains, excludedDomains)
            for (exclude in excludeElements) {
                assertEquals(
                    """path="." obrigatório em <exclude domain="${exclude.getAttribute("domain")}"> de <$sectionName>""",
                    ".",
                    exclude.getAttribute("path"),
                )
            }
            assertEquals("nenhum <include> em <$sectionName>", 0, section.getElementsByTagName("include").length)
        }

        val netConfigFile = File(moduleDir, "src/main/res/xml/network_security_config.xml")
        assertTrue("falta network_security_config.xml", netConfigFile.isFile)
        val netConfigDoc = factory.newDocumentBuilder().parse(netConfigFile)
        val baseConfig = netConfigDoc.getElementsByTagName("base-config").item(0) as Element
        assertEquals("false", baseConfig.getAttribute("cleartextTrafficPermitted"))
        val certs = baseConfig.getElementsByTagName("certificates")
        val certSources = (0 until certs.length)
            .map { (certs.item(it) as Element).getAttribute("src") }
            .toSet()
        assertEquals("apenas CAs do sistema", setOf("system"), certSources)
    }

    @Test fun `styles xml sets window background and disables force dark with targetApi 29`() {
        val stylesFile = File(moduleDir, "src/main/res/values/styles.xml")
        assertTrue("falta android-app/src/main/res/values/styles.xml", stylesFile.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(stylesFile)
        val styles = doc.getElementsByTagName("style")
        val theme = (0 until styles.length)
            .map { styles.item(it) as Element }
            .firstOrNull { it.getAttribute("name") == "Theme.BarberFlow" }
            ?: error("Theme.BarberFlow não está em styles.xml")
        assertEquals("android:style/Theme.Material.Light.NoActionBar", theme.getAttribute("parent"))
        val itemNodes = theme.getElementsByTagName("item")
        val items = (0 until itemNodes.length)
            .map { itemNodes.item(it) as Element }
            .associateBy { it.getAttribute("name") }
        assertEquals("sans", items.getValue("android:fontFamily").textContent.trim())
        assertEquals("#A23B5F", items.getValue("android:colorAccent").textContent.trim())
        assertEquals("#FAF6F4", items.getValue("android:windowBackground").textContent.trim())
        val forceDark = items["android:forceDarkAllowed"] ?: error("falta android:forceDarkAllowed em styles.xml")
        assertEquals("false", forceDark.textContent.trim())
        assertEquals("29", forceDark.getAttributeNS(TOOLS_NS, "targetApi"))
    }

    @Test fun `strings xml defines app and notification listener labels`() {
        val stringsFile = File(moduleDir, "src/main/res/values/strings.xml")
        assertTrue("falta android-app/src/main/res/values/strings.xml", stringsFile.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(stringsFile)
        val stringNodes = doc.getElementsByTagName("string")
        val stringElements = (0 until stringNodes.length).map { stringNodes.item(it) as Element }
        val names = stringElements.map { it.getAttribute("name") }
        assertEquals("nomes duplicados em strings.xml", names.size, names.toSet().size)
        val strings = stringElements.associate { it.getAttribute("name") to it.textContent }
        assertEquals("Salão em Dia", strings["app_name"])
        assertEquals("Salão em Dia — mensagens", strings["notification_listener_label"])
    }

    @Test fun `styles v31 xml matches base theme and sets splash screen background`() {
        val stylesV31File = File(moduleDir, "src/main/res/values-v31/styles.xml")
        assertTrue("falta android-app/src/main/res/values-v31/styles.xml", stylesV31File.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(stylesV31File)
        val styles = doc.getElementsByTagName("style")
        val theme = (0 until styles.length)
            .map { styles.item(it) as Element }
            .firstOrNull { it.getAttribute("name") == "Theme.BarberFlow" }
            ?: error("Theme.BarberFlow não está em values-v31/styles.xml")
        assertEquals("android:style/Theme.Material.Light.NoActionBar", theme.getAttribute("parent"))
        val itemNodes = theme.getElementsByTagName("item")
        val items = (0 until itemNodes.length)
            .map { itemNodes.item(it) as Element }
            .associateBy { it.getAttribute("name") }
        assertEquals("sans", items.getValue("android:fontFamily").textContent.trim())
        assertEquals("#A23B5F", items.getValue("android:colorAccent").textContent.trim())
        assertEquals("#FAF6F4", items.getValue("android:windowBackground").textContent.trim())
        assertEquals("false", items.getValue("android:forceDarkAllowed").textContent.trim())
        assertEquals("#FAF6F4", items.getValue("android:windowSplashScreenBackground").textContent.trim())
    }

    @Test fun `manifest references string labels and disables predictive back callback`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val manifestDoc = factory.newDocumentBuilder().parse(File(moduleDir, "src/main/AndroidManifest.xml"))
        val app = manifestDoc.getElementsByTagName("application").item(0) as Element
        assertEquals("@string/app_name", app.getAttributeNS(ANDROID_NS, "label"))
        assertEquals("false", app.getAttributeNS(ANDROID_NS, "enableOnBackInvokedCallback"))
        val services = manifestDoc.getElementsByTagName("service")
        val listener = (0 until services.length)
            .map { services.item(it) as Element }
            .firstOrNull { it.getAttributeNS(ANDROID_NS, "name") == ".messaging.WhatsAppNotificationService" }
            ?: error("WhatsAppNotificationService não está no manifesto")
        assertEquals("@string/notification_listener_label", listener.getAttributeNS(ANDROID_NS, "label"))
    }

    @Test fun `manifest uses adaptive launcher icons and preserves ic_salao_em_dia vector`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val manifestDoc = factory.newDocumentBuilder().parse(File(moduleDir, "src/main/AndroidManifest.xml"))
        val app = manifestDoc.getElementsByTagName("application").item(0) as Element
        assertEquals("@mipmap/ic_launcher", app.getAttributeNS(ANDROID_NS, "icon"))
        assertEquals("@mipmap/ic_launcher_round", app.getAttributeNS(ANDROID_NS, "roundIcon"))

        val playText = File(moduleDir, "src/play/AndroidManifest.xml").readText()
        assertFalse("src/play/AndroidManifest.xml não pode sobrescrever android:icon", playText.contains("android:icon"))
        assertFalse("src/play/AndroidManifest.xml não pode sobrescrever android:roundIcon", playText.contains("android:roundIcon"))

        val legacyVector = File(moduleDir, "src/main/res/drawable/ic_salao_em_dia.xml")
        assertTrue("ic_salao_em_dia.xml deve ser mantido", legacyVector.isFile)
        val legacyDoc = factory.newDocumentBuilder().parse(legacyVector)
        assertEquals("vector", legacyDoc.documentElement.tagName)
    }

    @Test fun `adaptive launcher icons define background foreground and monochrome layers for Android 8 to 16`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }

        for (name in listOf("ic_launcher.xml", "ic_launcher_round.xml")) {
            val file = File(moduleDir, "src/main/res/mipmap-anydpi-v26/$name")
            assertTrue("falta mipmap-anydpi-v26/$name", file.isFile)
            val doc = factory.newDocumentBuilder().parse(file)
            val root = doc.documentElement
            assertEquals("adaptive-icon", root.tagName)
            val bg = root.getElementsByTagName("background").item(0) as? Element
                ?: error("falta <background> em $name")
            val fg = root.getElementsByTagName("foreground").item(0) as? Element
                ?: error("falta <foreground> em $name")
            val mono = root.getElementsByTagName("monochrome").item(0) as? Element
                ?: error("falta <monochrome> em $name")
            assertEquals("@drawable/ic_launcher_background", bg.getAttributeNS(ANDROID_NS, "drawable"))
            assertEquals("@drawable/ic_launcher_foreground", fg.getAttributeNS(ANDROID_NS, "drawable"))
            assertEquals("@drawable/ic_launcher_monochrome", mono.getAttributeNS(ANDROID_NS, "drawable"))
        }

        fun parseVector(fileName: String): Element {
            val file = File(moduleDir, "src/main/res/drawable/$fileName")
            assertTrue("falta drawable/$fileName", file.isFile)
            val root = factory.newDocumentBuilder().parse(file).documentElement
            assertEquals("vector", root.tagName)
            assertEquals("108dp", root.getAttributeNS(ANDROID_NS, "width"))
            assertEquals("108dp", root.getAttributeNS(ANDROID_NS, "height"))
            assertEquals("108", root.getAttributeNS(ANDROID_NS, "viewportWidth"))
            assertEquals("108", root.getAttributeNS(ANDROID_NS, "viewportHeight"))
            return root
        }

        val bgRoot = parseVector("ic_launcher_background.xml")
        val bgPaths = bgRoot.getElementsByTagName("path")
        assertEquals(1, bgPaths.length)
        assertEquals("#A23B5F", (bgPaths.item(0) as Element).getAttributeNS(ANDROID_NS, "fillColor"))

        val legacyPaths = factory.newDocumentBuilder()
            .parse(File(moduleDir, "src/main/res/drawable/ic_salao_em_dia.xml"))
            .documentElement
            .getElementsByTagName("path")
        val expectedArtPaths = listOf(
            (legacyPaths.item(1) as Element).getAttributeNS(ANDROID_NS, "pathData"),
            (legacyPaths.item(2) as Element).getAttributeNS(ANDROID_NS, "pathData"),
        )

        fun assertArtLayer(fileName: String, expectedColors: List<String>) {
            val root = parseVector(fileName)
            val groups = root.getElementsByTagName("group")
            assertEquals(1, groups.length)
            val group = groups.item(0) as Element
            assertEquals("1.25", group.getAttributeNS(ANDROID_NS, "scaleX"))
            assertEquals("1.25", group.getAttributeNS(ANDROID_NS, "scaleY"))
            assertEquals("24", group.getAttributeNS(ANDROID_NS, "translateX"))
            assertEquals("24", group.getAttributeNS(ANDROID_NS, "translateY"))
            val paths = group.getElementsByTagName("path")
            assertEquals(2, paths.length)
            val elements = (0 until paths.length).map { paths.item(it) as Element }
            assertEquals(expectedColors, elements.map { it.getAttributeNS(ANDROID_NS, "fillColor") })
            assertEquals(expectedArtPaths, elements.map { it.getAttributeNS(ANDROID_NS, "pathData") })
        }

        assertArtLayer("ic_launcher_foreground.xml", listOf("#FFFFFF", "#F8E6EC"))
        assertArtLayer("ic_launcher_monochrome.xml", listOf("#000000", "#000000"))
    }

    @Test fun `proguard rules dontwarn every org robolectric class literal referenced in main sources`() {
        val pattern = Regex(""""(org\.robolectric(?:\.[A-Za-z0-9_]+)+)"""")
        val referenced = sources
            .flatMap { file -> pattern.findAll(file.readText()).map { it.groupValues[1] }.toList() }
            .toSet()
        assertTrue(
            "esperava encontrar ao menos org.robolectric.RuntimeEnvironment em src/main/java",
            "org.robolectric.RuntimeEnvironment" in referenced,
        )
        val proguardRules = File(moduleDir, "proguard-rules.pro").readLines()
            .map { it.substringBefore('#').trim() }
            .toSet()
        val missing = referenced.filterNot { cls -> "-dontwarn $cls" in proguardRules }.sorted()
        assertEquals("faltam regras -dontwarn em proguard-rules.pro", emptyList<String>(), missing)
    }

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private const val TOOLS_NS = "http://schemas.android.com/tools"
    }
}
