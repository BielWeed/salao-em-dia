package com.barberflow.app.conversation

// Listas da Adega: só alimentam os casos copiados de lá, para a peça continuar igual à original.
private val ADEGA_IGNORED_WORDS: Set<String> = setOf(
    "quero", "queria", "gostaria", "uma", "um", "uns", "umas", "tem",
    "me ve", "manda", "mande", "traz", "por favor", "favor", "pfv", "pf",
    "gelada", "gelado", "geladas", "gelados", "natural", "naturais",
    "qual", "quais", "voce", "voces", "vc", "vcs", "ver", "opcoes", "tipos", "ai",
    "quente", "fria", "frio", "trincando",
)

/** Palavras genéricas de embalagem e tamanho, ignoradas se não fizerem parte do nome que casou. */
private val ADEGA_DETAIL_WORDS: Set<String> = setOf(
    "lata", "latas", "latinha", "latinhas", "latao", "latoes",
    "fardo", "fardos", "caixa", "caixas", "cx",
    "unidade", "unidades", "un", "und",
    "garrafa", "garrafas", "garrafao",
    "long", "neck", "longneck",
    "ml", "l", "litro", "litros", "litrao", "litrinho",
    "kg", "kilo", "kilos", "quilo", "quilos",
    "g", "gr", "grama", "gramas",
    "pack", "pet", "barril", "galao", "saco", "pacote", "pote",
    "retornavel", "descartavel",
)

/** Grafias alternativas de tipos genéricos de bebida (sem marcas nem equivalente para "sem álcool"). */
private val ADEGA_EQUIVALENTS: List<Set<String>> = listOf(
    setOf("whisky", "whiskey", "uisque"),
    setOf("vodka", "vodca"),
    setOf("gin", "gim"),
    setOf("chopp", "chope"),
    setOf("refrigerante", "refri"),
)

/** Expectativa declarativa para cada linha da tabela de casos. */
sealed interface ExpectedNameMatch {
    /** [exact] nulo = tanto faz se houve erro de escrita. */
    data class Clear(val id: String, val exact: Boolean? = null) : ExpectedNameMatch
    data class Several(val ids: List<String>) : ExpectedNameMatch
    data class Type(val ids: List<String>, val group: String) : ExpectedNameMatch
    data class Related(val ids: List<String>) : ExpectedNameMatch
    data class MaybeContaining(val requiredId: String, val forbiddenIds: Set<String> = emptySet()) : ExpectedNameMatch
    data object NotTypeAndNotClear : ExpectedNameMatch
    data object NotClear : ExpectedNameMatch
    data object None : ExpectedNameMatch
}

/** Uma linha da tabela de casos: texto escrito, entradas, configurações e resultado esperado. */
data class NameSimilarityCase(
    val text: String,
    val entries: List<NameEntry>,
    val expected: ExpectedNameMatch,
    val ignoredWords: Set<String> = emptySet(),
    val detailWords: Set<String> = emptySet(),
    val equivalents: List<Set<String>> = emptyList(),
)

/** Tabela de casos do desenho (`docs/adega/busca-por-nome-0456.md`), apenas dados. */
object NameSimilarityCases {

    val DRINK_IGNORED_WORDS: Set<String> = ADEGA_IGNORED_WORDS
    val DRINK_DETAIL_WORDS: Set<String> = ADEGA_DETAIL_WORDS
    val DRINK_EQUIVALENTS: List<Set<String>> = ADEGA_EQUIVALENTS

    val FOOD_IGNORED_WORDS: Set<String> = setOf("quero", "queria", "uma", "um", "tem", "me ve", "por favor")
    val FOOD_EQUIVALENTS: List<Set<String>> = listOf(setOf("esfiha", "esfirra"))

    val DRINK_CATALOG: List<NameEntry> = listOf(
        NameEntry("heineken", "Heineken", "Cervejas"),
        NameEntry("heineken-ln", "Heineken Long Neck", "Cervejas"),
        NameEntry("brahma", "Brahma", "Cervejas"),
        NameEntry("skol", "Skol", "Cervejas"),
        NameEntry("sol", "Sol", "Cervejas"),
        NameEntry("stella", "Stella Artois", "Cervejas"),
        NameEntry("budweiser", "Budweiser", "Cervejas"),
        NameEntry("corona", "Corona", "Cervejas"),
        NameEntry("original", "Original", "Cervejas"),
        NameEntry("bohemia", "Bohemia", "Cervejas"),
        NameEntry("cachaca-51", "Cachaça 51", "Destilados"),
        NameEntry("red-label", "Whisky Red Label", "Destilados"),
        NameEntry("smirnoff", "Vodka Smirnoff", "Destilados"),
        NameEntry("coca-cola", "Coca-Cola", "Refrigerantes e Águas"),
        NameEntry("agua-tonica", "Água tônica", "Refrigerantes e Águas"),
        NameEntry("gelo-filtrado", "Gelo filtrado", "Gelo e Carvão"),
        NameEntry("gelo-coco", "Gelo de coco", "Gelo e Carvão"),
        NameEntry("carvao", "Carvão", "Gelo e Carvão"),
        NameEntry("amendoim", "Amendoim", "Petiscos"),
    )

    val ALL_BEER_IDS: List<String> = listOf(
        "heineken", "heineken-ln", "brahma", "skol", "sol",
        "stella", "budweiser", "corona", "original", "bohemia",
    )

    val MULTI_WATER_CATALOG: List<NameEntry> = listOf(
        NameEntry("coca-cola", "Coca-Cola", "Refrigerantes e Águas"),
        NameEntry("agua-mineral", "Água mineral", "Refrigerantes e Águas"),
        NameEntry("agua-tonica", "Água tônica", "Refrigerantes e Águas"),
    )

    val GIN_CATALOG: List<NameEntry> = listOf(
        NameEntry("tanqueray", "Tanqueray", "Gin"),
        NameEntry("beefeater", "Beefeater", "Gin"),
        NameEntry("combo-gin", "Combo Gin + Energético", "Destilados"),
        NameEntry("heineken", "Heineken", "Cervejas"),
    )

    val SKOL_WITHOUT_SOL_CATALOG: List<NameEntry> = DRINK_CATALOG.filterNot { it.id == "sol" }

    val EXACT_NAME_VS_TYPO_TYPE_CATALOG: List<NameEntry> = listOf(
        NameEntry("heineken", "Heineken", "Cervejas"),
        NameEntry("brahma", "Brahma", "Cervejas"),
        NameEntry("serveja-prod", "Serveja", "Outros"),
    )

    val VEGETARIAN_CATALOG: List<NameEntry> = listOf(
        NameEntry("pizza-veg", "Pizza vegetariana", "Pizzas"),
        NameEntry("lasanha", "Lasanha", "Massas", extraTexts = listOf("massa vegetariana")),
        NameEntry("pizza-calabresa", "Pizza calabresa", "Pizzas"),
    )

    val ZERO_CATALOG: List<NameEntry> = listOf(
        NameEntry("coca-zero", "Coca-Cola Zero", "Refrigerantes"),
        NameEntry("heineken-zero", "Heineken Zero", "Cervejas"),
        NameEntry("coca-cola", "Coca-Cola", "Refrigerantes"),
    )

    val SEM_ALCOOL_PRESENT_CATALOG: List<NameEntry> = listOf(
        NameEntry("heineken", "Heineken", "Cervejas"),
        NameEntry("itaipava-sem-alcool", "Itaipava sem álcool", "Cervejas"),
    )

    val SEM_ALCOOL_ABSENT_CATALOG: List<NameEntry> = listOf(
        NameEntry("heineken", "Heineken", "Cervejas"),
        NameEntry("heineken-zero", "Heineken Zero", "Cervejas"),
    )

    val SEM_GLUTEN_ABSENT_CATALOG: List<NameEntry> = listOf(
        NameEntry("pao-queijo", "Pão de queijo", "Salgados"),
        NameEntry("bolo", "Bolo", "Doces"),
    )

    val WINE_CATALOG: List<NameEntry> = listOf(
        NameEntry("vinho-seco", "Vinho tinto seco", "Vinhos"),
        NameEntry("vinho-suave", "Vinho tinto suave", "Vinhos"),
        NameEntry("gin-seco", "Gin seco", "Destilados"),
    )

    val ENERGY_CATALOG: List<NameEntry> = listOf(
        NameEntry("monster", "Monster", "Energéticos"),
        NameEntry("combo-gin-energ", "Combo Gin + Energético", "Combos"),
    )

    val SUBSTRING_GUARD_CATALOG: List<NameEntry> = listOf(
        NameEntry("encarnado", "Molho encarnado", "Molhos"),
        NameEntry("chuva", "Bolinho de chuva", "Doces"),
        NameEntry("suco-limao", "Suco de limão", "Bebidas"),
    )

    val FOOD_CATALOG: List<NameEntry> = listOf(
        NameEntry("pao-queijo", "Pão de queijo", "Salgados"),
        NameEntry("suco-laranja", "Suco de laranja", "Bebidas"),
        NameEntry("suco-uva", "Suco de uva", "Bebidas"),
        NameEntry("coca-cola", "Coca-Cola", "Bebidas"),
        NameEntry("x-bacon", "X-bacon", "Lanches"),
        NameEntry("x-salada", "X-salada", "Lanches"),
        NameEntry("bife", "Bife acebolado com arroz e feijão", "Pratos"),
        NameEntry("carne-pastel", "Carne", "Pastéis"),
        NameEntry("carne-esfirra", "Carne", "Esfirras"),
    )

    private fun drink(text: String, expected: ExpectedNameMatch): NameSimilarityCase = NameSimilarityCase(
        text = text,
        entries = DRINK_CATALOG,
        expected = expected,
        ignoredWords = DRINK_IGNORED_WORDS,
        detailWords = DRINK_DETAIL_WORDS,
        equivalents = DRINK_EQUIVALENTS,
    )

    private fun food(
        text: String,
        expected: ExpectedNameMatch,
        equivalents: List<Set<String>> = emptyList(),
    ): NameSimilarityCase = NameSimilarityCase(
        text = text,
        entries = FOOD_CATALOG,
        expected = expected,
        ignoredWords = FOOD_IGNORED_WORDS,
        equivalents = equivalents,
    )

    val DRINK_CASES: List<NameSimilarityCase> = listOf(
        // Stella Artois
        drink("stella artois", ExpectedNameMatch.Clear("stella")),
        drink("STELLA ARTOIS", ExpectedNameMatch.Clear("stella")),
        drink("Stella Arton", ExpectedNameMatch.Clear("stella")),
        drink("stela artois", ExpectedNameMatch.Clear("stella")),
        drink("stella", ExpectedNameMatch.Clear("stella")),
        drink("quero uma stella gelada", ExpectedNameMatch.Clear("stella")),
        drink("stella long neck", ExpectedNameMatch.Clear("stella")),

        // Brahma e Budweiser
        drink("brama", ExpectedNameMatch.Clear("brahma")),
        drink("Brahma!", ExpectedNameMatch.Clear("brahma")),
        drink("brhama", ExpectedNameMatch.Clear("brahma")),
        drink("budwaiser", ExpectedNameMatch.Clear("budweiser")),
        drink("budweizer", ExpectedNameMatch.Clear("budweiser")),
        drink("budweisser", ExpectedNameMatch.Clear("budweiser")),

        // Vodka, Coca, Whisky, Água tônica, Carvão, Amendoim, Skol, Sol, 51
        drink("smirnof", ExpectedNameMatch.Clear("smirnoff")),
        drink("vodka", ExpectedNameMatch.Clear("smirnoff")),
        drink("vodca smirnoff", ExpectedNameMatch.Clear("smirnoff")),
        drink("coca", ExpectedNameMatch.Clear("coca-cola")),
        drink("coca cola", ExpectedNameMatch.Clear("coca-cola")),
        drink("cocacola", ExpectedNameMatch.Clear("coca-cola")),
        drink("coca-cola lata", ExpectedNameMatch.Clear("coca-cola")),
        drink("red label", ExpectedNameMatch.Clear("red-label")),
        drink("uisque red label", ExpectedNameMatch.Clear("red-label")),
        drink("wisky", ExpectedNameMatch.Clear("red-label", exact = false)),
        drink("whiskys", ExpectedNameMatch.Clear("red-label")),
        drink("heine ken long neck", ExpectedNameMatch.Clear("heineken-ln")),
        drink("agua tonica", ExpectedNameMatch.Clear("agua-tonica")),
        drink("carvao", ExpectedNameMatch.Clear("carvao")),
        drink("carvão", ExpectedNameMatch.Clear("carvao")),
        drink("amendoin", ExpectedNameMatch.Clear("amendoim")),
        drink("skol", ExpectedNameMatch.Clear("skol")),
        drink("sol", ExpectedNameMatch.Clear("sol")),
        drink("51", ExpectedNameMatch.Clear("cachaca-51")),
        drink("cachaca 51", ExpectedNameMatch.Clear("cachaca-51")),
        drink("coco", ExpectedNameMatch.Clear("gelo-coco")),

        // Heineken (Clear Long Neck e Several para os dois)
        drink("heineken long neck", ExpectedNameMatch.Clear("heineken-ln")),
        drink("heineken", ExpectedNameMatch.Several(listOf("heineken", "heineken-ln"))),
        drink("heinekem", ExpectedNameMatch.Several(listOf("heineken", "heineken-ln"))),
        drink("eineken", ExpectedNameMatch.Several(listOf("heineken", "heineken-ln"))),

        // Gelo (os dois gelos, sem o Carvão)
        drink("gelo", ExpectedNameMatch.Type(listOf("gelo-filtrado", "gelo-coco"), "Gelo e Carvão")),

        // Maybe obrigatório, nunca Clear
        drink("estela", ExpectedNameMatch.MaybeContaining("stella")),
        drink("scol", ExpectedNameMatch.MaybeContaining("skol")),
        drink("corna", ExpectedNameMatch.MaybeContaining("corona")),
        drink("corda", ExpectedNameMatch.NotClear),
        drink("copo", ExpectedNameMatch.NotClear),

        // Tipos de produto (categorias)
        drink("cerveja", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("cervejas", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("serveja", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("servejas", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("CERVEJA!", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("quais cervejas vocês têm?", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("quero cerveja", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("cerveja lata", ExpectedNameMatch.Type(ALL_BEER_IDS, "Cervejas")),
        drink("refrigerante", ExpectedNameMatch.Type(listOf("coca-cola", "agua-tonica"), "Refrigerantes e Águas")),
        drink("refrigerantes", ExpectedNameMatch.Type(listOf("coca-cola", "agua-tonica"), "Refrigerantes e Águas")),
        drink("refrigerente", ExpectedNameMatch.Type(listOf("coca-cola", "agua-tonica"), "Refrigerantes e Águas")),
        drink("água", ExpectedNameMatch.Clear("agua-tonica")),
        drink("agua", ExpectedNameMatch.Clear("agua-tonica")),
        drink("aguas", ExpectedNameMatch.Clear("agua-tonica")),
        drink("petisco", ExpectedNameMatch.Type(listOf("amendoim"), "Petiscos")),
        drink("petiscos", ExpectedNameMatch.Type(listOf("amendoim"), "Petiscos")),

        // Multi-água (não traz Coca-Cola) e Gin (categoria + combo em outra)
        NameSimilarityCase(
            text = "água",
            entries = MULTI_WATER_CATALOG,
            expected = ExpectedNameMatch.Type(listOf("agua-mineral", "agua-tonica"), "Refrigerantes e Águas"),
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
            equivalents = DRINK_EQUIVALENTS,
        ),
        NameSimilarityCase(
            text = "aguas",
            entries = MULTI_WATER_CATALOG,
            expected = ExpectedNameMatch.Type(listOf("agua-mineral", "agua-tonica"), "Refrigerantes e Águas"),
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
            equivalents = DRINK_EQUIVALENTS,
        ),
        NameSimilarityCase(
            text = "gin",
            entries = GIN_CATALOG,
            expected = ExpectedNameMatch.Type(listOf("tanqueray", "beefeater", "combo-gin"), "Gin"),
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
            equivalents = DRINK_EQUIVALENTS,
        ),
        NameSimilarityCase(
            text = "sol",
            entries = SKOL_WITHOUT_SOL_CATALOG,
            expected = ExpectedNameMatch.None,
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
            equivalents = DRINK_EQUIVALENTS,
        ),
        NameSimilarityCase(
            text = "serveja",
            entries = EXACT_NAME_VS_TYPO_TYPE_CATALOG,
            expected = ExpectedNameMatch.Clear("serveja-prod"),
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
            equivalents = DRINK_EQUIVALENTS,
        ),
    )

    val NEGATIVE_CASES: List<NameSimilarityCase> = listOf(
        // Não podem casar (None)
        drink("oi", ExpectedNameMatch.None),
        drink("bom dia", ExpectedNameMatch.None),
        drink("boa noite", ExpectedNameMatch.None),
        drink("obrigado", ExpectedNameMatch.None),
        drink("sim", ExpectedNameMatch.None),
        drink("não", ExpectedNameMatch.None),
        drink("pix", ExpectedNameMatch.None),
        drink("dinheiro", ExpectedNameMatch.None),
        drink("rua das flores 120", ExpectedNameMatch.None),
        drink("centro", ExpectedNameMatch.None),
        drink("quanto custa a entrega", ExpectedNameMatch.None),
        drink("cadê meu pedido", ExpectedNameMatch.None),
        drink("blz", ExpectedNameMatch.None),
        drink("kkkk", ExpectedNameMatch.None),
        drink("aaaaaaa", ExpectedNameMatch.None),
        drink("?", ExpectedNameMatch.None),
        drink("👍", ExpectedNameMatch.None),
        drink("", ExpectedNameMatch.None),
        drink("   ", ExpectedNameMatch.None),
        drink("quero uma lata", ExpectedNameMatch.None),
        drink("7", ExpectedNameMatch.None),
        drink("2024", ExpectedNameMatch.None),
        drink("https://exemplo.com", ExpectedNameMatch.None),
        drink("quero uma cerveja heineken bem gelada para entregar aqui em casa agora", ExpectedNameMatch.None),

        // Não viram tipo
        drink("certeza", ExpectedNameMatch.None),
        drink("serviço", ExpectedNameMatch.None),
        drink("veja", ExpectedNameMatch.None),
        drink("cereja", ExpectedNameMatch.None),
        drink("gela", ExpectedNameMatch.NotTypeAndNotClear),
        drink("pet", ExpectedNameMatch.None),
        drink("e", ExpectedNameMatch.None),
        drink("de", ExpectedNameMatch.None),
    )

    val RELATED_CASES: List<NameSimilarityCase> = listOf(
        NameSimilarityCase("vegetariano", VEGETARIAN_CATALOG, ExpectedNameMatch.Related(listOf("pizza-veg", "lasanha"))),
        NameSimilarityCase("vegetariana", VEGETARIAN_CATALOG, ExpectedNameMatch.Related(listOf("pizza-veg", "lasanha"))),
        NameSimilarityCase("vegetarianos", VEGETARIAN_CATALOG, ExpectedNameMatch.Related(listOf("pizza-veg", "lasanha"))),
        // Erro de escrita casa no nome (Pizza vegetariana), mas nunca puxa Lasanha de extraTexts.
        NameSimilarityCase("vejetariana", VEGETARIAN_CATALOG, ExpectedNameMatch.Clear("pizza-veg")),
        NameSimilarityCase(
            text = "vejetariana",
            entries = listOf(NameEntry("lasanha", "Lasanha", "Massas", extraTexts = listOf("massa vegetariana"))),
            expected = ExpectedNameMatch.None,
        ),

        NameSimilarityCase("zero", ZERO_CATALOG, ExpectedNameMatch.Several(listOf("coca-zero", "heineken-zero"))),

        NameSimilarityCase(
            text = "sem álcool",
            entries = SEM_ALCOOL_PRESENT_CATALOG,
            expected = ExpectedNameMatch.Clear("itaipava-sem-alcool"),
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
        ),
        NameSimilarityCase(
            text = "sem alcool",
            entries = SEM_ALCOOL_PRESENT_CATALOG,
            expected = ExpectedNameMatch.Clear("itaipava-sem-alcool"),
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
        ),
        NameSimilarityCase(
            text = "cerveja sem álcool",
            entries = SEM_ALCOOL_PRESENT_CATALOG,
            expected = ExpectedNameMatch.Clear("itaipava-sem-alcool"),
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
        ),
        NameSimilarityCase(
            text = "sem alcol",
            entries = SEM_ALCOOL_PRESENT_CATALOG,
            expected = ExpectedNameMatch.None,
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
        ),
        NameSimilarityCase(
            text = "sem álcool",
            entries = SEM_ALCOOL_ABSENT_CATALOG,
            expected = ExpectedNameMatch.None,
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
        ),
        NameSimilarityCase(
            text = "cerveja sem álcool",
            entries = SEM_ALCOOL_ABSENT_CATALOG,
            expected = ExpectedNameMatch.None,
            ignoredWords = DRINK_IGNORED_WORDS,
            detailWords = DRINK_DETAIL_WORDS,
        ),
        NameSimilarityCase("sem glúten", SEM_GLUTEN_ABSENT_CATALOG, ExpectedNameMatch.None),
        NameSimilarityCase("sem gluten", SEM_GLUTEN_ABSENT_CATALOG, ExpectedNameMatch.None),

        NameSimilarityCase("vinho seco", WINE_CATALOG, ExpectedNameMatch.Clear("vinho-seco")),
        NameSimilarityCase(
            text = "energético",
            entries = ENERGY_CATALOG,
            expected = ExpectedNameMatch.Type(listOf("monster", "combo-gin-energ"), "Energéticos"),
        ),
        NameSimilarityCase(
            text = "energeticos",
            entries = ENERGY_CATALOG,
            expected = ExpectedNameMatch.Type(listOf("monster", "combo-gin-energ"), "Energéticos"),
        ),

        // Pedaço solto não casa; plurais em -ão contam
        NameSimilarityCase("carne", SUBSTRING_GUARD_CATALOG, ExpectedNameMatch.None),
        NameSimilarityCase("uva", SUBSTRING_GUARD_CATALOG, ExpectedNameMatch.None),
        NameSimilarityCase("limões", SUBSTRING_GUARD_CATALOG, ExpectedNameMatch.Clear("suco-limao")),
        NameSimilarityCase("limoes", SUBSTRING_GUARD_CATALOG, ExpectedNameMatch.Clear("suco-limao")),
    )

    val FOOD_CASES: List<NameSimilarityCase> = listOf(
        food("pao", ExpectedNameMatch.Clear("pao-queijo")),
        food("pão", ExpectedNameMatch.Clear("pao-queijo")),
        food("pães", ExpectedNameMatch.Clear("pao-queijo")),
        food("suco", ExpectedNameMatch.Several(listOf("suco-laranja", "suco-uva"))),
        food("sucos", ExpectedNameMatch.Several(listOf("suco-laranja", "suco-uva"))),
        food("coca", ExpectedNameMatch.Clear("coca-cola")),
        food("x-bacon", ExpectedNameMatch.Clear("x-bacon")),
        food("x bacon", ExpectedNameMatch.Clear("x-bacon")),
        food("xbacon", ExpectedNameMatch.Clear("x-bacon")),
        food("xis bacon", ExpectedNameMatch.MaybeContaining("x-bacon", forbiddenIds = setOf("x-salada"))),
        food("bife", ExpectedNameMatch.Clear("bife")),
        food("bife acebolado", ExpectedNameMatch.Clear("bife")),
        food("bife acebolado com arroz", ExpectedNameMatch.Clear("bife")),
        food("arroz", ExpectedNameMatch.MaybeContaining("bife")),
        food("feijão", ExpectedNameMatch.MaybeContaining("bife")),
        food("feijao", ExpectedNameMatch.MaybeContaining("bife")),
        food("carne", ExpectedNameMatch.Several(listOf("carne-pastel", "carne-esfirra"))),
        food("pastel", ExpectedNameMatch.Type(listOf("carne-pastel"), "Pastéis")),
        food("pasteis", ExpectedNameMatch.Type(listOf("carne-pastel"), "Pastéis")),
        food("pastéis", ExpectedNameMatch.Type(listOf("carne-pastel"), "Pastéis")),
        food("esfirra", ExpectedNameMatch.Type(listOf("carne-esfirra"), "Esfirras")),
        food("esfiha", ExpectedNameMatch.Type(listOf("carne-esfirra"), "Esfirras"), equivalents = FOOD_EQUIVALENTS),
        food("mão", ExpectedNameMatch.None),
        food("são", ExpectedNameMatch.None),
        food("chão", ExpectedNameMatch.None),
        food("soco", ExpectedNameMatch.NotClear),
        food("cota", ExpectedNameMatch.NotClear),
    )

    private fun one(text: String, expected: ExpectedNameMatch, vararg entries: NameEntry) =
        NameSimilarityCase(text, entries.toList(), expected, ignoredWords = FOOD_IGNORED_WORDS)

    private fun dish(name: String, description: String = "", group: String = "Pratos") =
        NameEntry(name, name, group, listOf(description))

    /** Casos mandados pelo Rango: relacionados pela descrição, negação e nomes que começam igual. */
    val RESTAURANT_CASES: List<NameSimilarityCase> = listOf(
        one(
            "vegetariano",
            ExpectedNameMatch.Related(listOf("Pizza vegetariana", "Panqueca")),
            dish("Panqueca", "recheio vegetariano"), dish("Pizza vegetariana"), dish("Margherita"), dish("Salada verde"),
            dish("Hambúrguer vegano"), dish("Torta", "não é vegetariano"), dish("Empada", "Massa leve, não vegetariano"),
        ),
        one("vegano", ExpectedNameMatch.None, dish("Pizza vegetariana")),
        one("vegetariano", ExpectedNameMatch.None, dish("Torta", "não é vegetariano"), dish("Hambúrguer vegano")),
        one(
            "frango",
            ExpectedNameMatch.Related(listOf("Filé de frango", "Frango grelhado", "Panqueca")),
            dish("Panqueca", "recheio de frango"), dish("Filé de frango"), dish("Frango grelhado"), dish("Torta", "sem frango"),
        ),
        one("parmejiana", ExpectedNameMatch.Clear("Parmegiana de frango", exact = false), dish("Parmegiana de frango"), dish("Bife")),
        one("portugesa", ExpectedNameMatch.Clear("Portuguesa", exact = false), dish("Portuguesa"), dish("Calabresa")),
        one(
            "sem glúten",
            ExpectedNameMatch.None,
            dish("Bolo", "contém glúten"), dish("Torta", "pode conter glúten"), dish("Pão", "não é sem glúten"),
        ),
        one("sem glúten", ExpectedNameMatch.Clear("Bolo"), dish("Bolo", "feito sem glúten"), dish("Torta", "contém glúten")),
        one("bolo sem glúten", ExpectedNameMatch.Clear("Bolo de milho"), dish("Bolo de milho", "sem glúten"), dish("Bolo de trigo")),
        one("bolo sem glúten", ExpectedNameMatch.None, dish("Bolo de milho"), dish("Bolo de trigo")),
        one("sem lactose", ExpectedNameMatch.None, dish("Suco", "sem açúcar"), dish("Vitamina", "zero lactose")),
        one("sem cebola", ExpectedNameMatch.None, dish("Bife acebolado"), dish("Anéis de cebola")),
        one("cebola", ExpectedNameMatch.Clear("Anéis de cebola"), dish("Pizza sem cebola"), dish("Anéis de cebola")),
        // Nome de pessoa (Salão e Barber): outro gênero acha, mas pergunta; o igual vence.
        one("adriana", ExpectedNameMatch.Clear("Adriano", exact = false), dish("Adriano"), dish("Fernanda")),
        one("adriana", ExpectedNameMatch.Clear("Adriana", exact = true), dish("Adriano"), dish("Adriana")),
        one("branca", ExpectedNameMatch.Several(listOf("Cachaça branca", "Vinho branco")), dish("Cachaça branca"), dish("Vinho branco")),
        // Alergia: "e", "ou" e vírgula continuam negando; na dúvida, não acha.
        one("sem glúten e lactose", ExpectedNameMatch.None, dish("Bolo", "Sem glúten, contém lactose")),
        one("bolo sem glúten, lactose", ExpectedNameMatch.None, dish("Bolo", "Sem glúten, contém lactose")),
        one("sem glúten nem lactose", ExpectedNameMatch.Clear("Torta"), dish("Bolo", "Sem glúten"), dish("Torta", "Sem glúten, sem lactose")),
        one("sem leite de vaca e ovo", ExpectedNameMatch.None, dish("Bolo", "sem leite, leva ovo")),
        one("bolo sem glúten e quero coca", ExpectedNameMatch.MaybeContaining("Bolo"), dish("Bolo", "Sem glúten"), dish("Coca", "sem gelo")),
        one("sem glúten/lactose", ExpectedNameMatch.None, dish("Bolo", "Sem glúten, contém lactose")),
        one("sem glúten lactose", ExpectedNameMatch.None, dish("Bolo", "Sem glúten, contém lactose")),
        one("sem glúten. lactose", ExpectedNameMatch.None, dish("Bolo", "Sem glúten, contém lactose")),
        one("sem glúten, por favor, e lactose", ExpectedNameMatch.None, dish("Bolo", "Sem glúten, contém lactose")),
        one("heineken sem álcool", ExpectedNameMatch.Clear("Heineken 0.0"), dish("Heineken 0.0", group = "Sem álcool"), dish("Heineken", group = "Cervejas")),
        // "Sem" na categoria vale para os itens dela, mas só quando ela é toda assim.
        one("cerveja sem álcool", ExpectedNameMatch.Clear("Heineken 0.0"), dish("Heineken 0.0", group = "Cervejas sem álcool"), dish("Skol", group = "Cervejas")),
        one("cerveja sem álcool", ExpectedNameMatch.None, dish("Skol", group = "Cervejas com e sem álcool")),
        one("skol sem álcool", ExpectedNameMatch.None, dish("Skol", group = "Cervejas e bebidas sem álcool")),
        one("coca", ExpectedNameMatch.None, dish("Cocada")),
        one("pastel", ExpectedNameMatch.None, dish("Pasta ao molho")),
        one("bolo", ExpectedNameMatch.None, dish("Bolonhesa")),
        one("suco", ExpectedNameMatch.None, dish("Sucupira")),
        one("mel", ExpectedNameMatch.None, dish("Melancia")),
        one("cerveja barata", ExpectedNameMatch.MaybeContaining("Brahma"), dish("Brahma", group = "Cervejas"), dish("Bife")),
    )

    val ALL: List<NameSimilarityCase> = DRINK_CASES + NEGATIVE_CASES + RELATED_CASES + FOOD_CASES + RESTAURANT_CASES
}
