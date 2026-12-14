package org.blindrss.android.translation

// One selectable translation target language: the name shown to the
// user and the language code string that is stored in settings and
// sent to the translation service. The stored value is always [code].
data class TranslationLanguagePreset(val name: String, val code: String) {
    val displayLabel: String get() = "$name ($code)"
}

// Translation target language presets, ported exactly (names, codes
// and list order) from the desktop (Python) edition:
// gui/dialogs.py, SettingsDialog._TRANSLATION_LANGUAGE_PRESETS.
//
// Desktop behaviour is presets PLUS free text, not presets-only: the
// desktop control is an editable ComboBox labelled "Choose a
// language or type a code (e.g. en, es, fr, pt-BR).", so Android
// keeps its free-text field and adds this preset list on top.
object TranslationLanguages {
    val PRESETS: List<TranslationLanguagePreset> = listOf(
        TranslationLanguagePreset("Abkhazian", "ab"),
        TranslationLanguagePreset("Afar", "aa"),
        TranslationLanguagePreset("Afrikaans", "af"),
        TranslationLanguagePreset("Akan", "ak"),
        TranslationLanguagePreset("Albanian", "sq"),
        TranslationLanguagePreset("Amharic", "am"),
        TranslationLanguagePreset("Arabic", "ar"),
        TranslationLanguagePreset("Aragonese", "an"),
        TranslationLanguagePreset("Armenian", "hy"),
        TranslationLanguagePreset("Assamese", "as"),
        TranslationLanguagePreset("Avaric", "av"),
        TranslationLanguagePreset("Avestan", "ae"),
        TranslationLanguagePreset("Aymara", "ay"),
        TranslationLanguagePreset("Azerbaijani", "az"),
        TranslationLanguagePreset("Bambara", "bm"),
        TranslationLanguagePreset("Bashkir", "ba"),
        TranslationLanguagePreset("Basque", "eu"),
        TranslationLanguagePreset("Belarusian", "be"),
        TranslationLanguagePreset("Bengali", "bn"),
        TranslationLanguagePreset("Bislama", "bi"),
        TranslationLanguagePreset("Bosnian", "bs"),
        TranslationLanguagePreset("Breton", "br"),
        TranslationLanguagePreset("Bulgarian", "bg"),
        TranslationLanguagePreset("Burmese", "my"),
        TranslationLanguagePreset("Catalan", "ca"),
        TranslationLanguagePreset("Chamorro", "ch"),
        TranslationLanguagePreset("Chechen", "ce"),
        TranslationLanguagePreset("Chichewa", "ny"),
        TranslationLanguagePreset("Chinese (Simplified)", "zh-CN"),
        TranslationLanguagePreset("Chinese (Traditional)", "zh-TW"),
        TranslationLanguagePreset("Chinese", "zh"),
        TranslationLanguagePreset("Church Slavic", "cu"),
        TranslationLanguagePreset("Chuvash", "cv"),
        TranslationLanguagePreset("Cornish", "kw"),
        TranslationLanguagePreset("Corsican", "co"),
        TranslationLanguagePreset("Cree", "cr"),
        TranslationLanguagePreset("Croatian", "hr"),
        TranslationLanguagePreset("Czech", "cs"),
        TranslationLanguagePreset("Danish", "da"),
        TranslationLanguagePreset("Divehi", "dv"),
        TranslationLanguagePreset("Dutch (Belgium)", "nl-BE"),
        TranslationLanguagePreset("Dutch", "nl"),
        TranslationLanguagePreset("Dzongkha", "dz"),
        TranslationLanguagePreset("English", "en"),
        TranslationLanguagePreset("Esperanto", "eo"),
        TranslationLanguagePreset("Estonian", "et"),
        TranslationLanguagePreset("Ewe", "ee"),
        TranslationLanguagePreset("Faroese", "fo"),
        TranslationLanguagePreset("Fijian", "fj"),
        TranslationLanguagePreset("Finnish", "fi"),
        TranslationLanguagePreset("French", "fr"),
        TranslationLanguagePreset("Fulah", "ff"),
        TranslationLanguagePreset("Galician", "gl"),
        TranslationLanguagePreset("Ganda", "lg"),
        TranslationLanguagePreset("Georgian", "ka"),
        TranslationLanguagePreset("German", "de"),
        TranslationLanguagePreset("Guarani", "gn"),
        TranslationLanguagePreset("Gujarati", "gu"),
        TranslationLanguagePreset("Haitian", "ht"),
        TranslationLanguagePreset("Hausa", "ha"),
        TranslationLanguagePreset("Hebrew", "he"),
        TranslationLanguagePreset("Herero", "hz"),
        TranslationLanguagePreset("Hindi", "hi"),
        TranslationLanguagePreset("Hiri Motu", "ho"),
        TranslationLanguagePreset("Hungarian", "hu"),
        TranslationLanguagePreset("Icelandic", "is"),
        TranslationLanguagePreset("Ido", "io"),
        TranslationLanguagePreset("Igbo", "ig"),
        TranslationLanguagePreset("Indonesian", "id"),
        TranslationLanguagePreset("Interlingua (International Auxiliary Language Association)", "ia"),
        TranslationLanguagePreset("Interlingue", "ie"),
        TranslationLanguagePreset("Inuktitut", "iu"),
        TranslationLanguagePreset("Inupiaq", "ik"),
        TranslationLanguagePreset("Irish", "ga"),
        TranslationLanguagePreset("Italian", "it"),
        TranslationLanguagePreset("Japanese", "ja"),
        TranslationLanguagePreset("Javanese", "jv"),
        TranslationLanguagePreset("Kalaallisut", "kl"),
        TranslationLanguagePreset("Kannada", "kn"),
        TranslationLanguagePreset("Kanuri", "kr"),
        TranslationLanguagePreset("Kashmiri", "ks"),
        TranslationLanguagePreset("Kazakh", "kk"),
        TranslationLanguagePreset("Khmer", "km"),
        TranslationLanguagePreset("Kikuyu", "ki"),
        TranslationLanguagePreset("Kinyarwanda", "rw"),
        TranslationLanguagePreset("Kirghiz", "ky"),
        TranslationLanguagePreset("Komi", "kv"),
        TranslationLanguagePreset("Kongo", "kg"),
        TranslationLanguagePreset("Korean", "ko"),
        TranslationLanguagePreset("Kuanyama", "kj"),
        TranslationLanguagePreset("Kurdish", "ku"),
        TranslationLanguagePreset("Lao", "lo"),
        TranslationLanguagePreset("Latin", "la"),
        TranslationLanguagePreset("Latvian", "lv"),
        TranslationLanguagePreset("Limburgan", "li"),
        TranslationLanguagePreset("Lingala", "ln"),
        TranslationLanguagePreset("Lithuanian", "lt"),
        TranslationLanguagePreset("Luba-Katanga", "lu"),
        TranslationLanguagePreset("Luxembourgish", "lb"),
        TranslationLanguagePreset("Macedonian", "mk"),
        TranslationLanguagePreset("Malagasy", "mg"),
        TranslationLanguagePreset("Malay (macrolanguage)", "ms"),
        TranslationLanguagePreset("Malayalam", "ml"),
        TranslationLanguagePreset("Maltese", "mt"),
        TranslationLanguagePreset("Manx", "gv"),
        TranslationLanguagePreset("Maori", "mi"),
        TranslationLanguagePreset("Marathi", "mr"),
        TranslationLanguagePreset("Marshallese", "mh"),
        TranslationLanguagePreset("Modern Greek (1453-)", "el"),
        TranslationLanguagePreset("Mongolian", "mn"),
        TranslationLanguagePreset("Nauruan", "na"),
        TranslationLanguagePreset("Navajo", "nv"),
        TranslationLanguagePreset("Ndonga", "ng"),
        TranslationLanguagePreset("Nepali (macrolanguage)", "ne"),
        TranslationLanguagePreset("North Ndebele", "nd"),
        TranslationLanguagePreset("Northern Sami", "se"),
        TranslationLanguagePreset("Norwegian", "no"),
        TranslationLanguagePreset("Norwegian Bokmal", "nb"),
        TranslationLanguagePreset("Norwegian Nynorsk", "nn"),
        TranslationLanguagePreset("Occitan (post 1500)", "oc"),
        TranslationLanguagePreset("Ojibwa", "oj"),
        TranslationLanguagePreset("Oriya (macrolanguage)", "or"),
        TranslationLanguagePreset("Oromo", "om"),
        TranslationLanguagePreset("Ossetian", "os"),
        TranslationLanguagePreset("Pali", "pi"),
        TranslationLanguagePreset("Panjabi", "pa"),
        TranslationLanguagePreset("Persian", "fa"),
        TranslationLanguagePreset("Polish", "pl"),
        TranslationLanguagePreset("Portuguese (Brazil)", "pt-BR"),
        TranslationLanguagePreset("Portuguese (Portugal)", "pt-PT"),
        TranslationLanguagePreset("Portuguese", "pt"),
        TranslationLanguagePreset("Pushto", "ps"),
        TranslationLanguagePreset("Quechua", "qu"),
        TranslationLanguagePreset("Romanian", "ro"),
        TranslationLanguagePreset("Romansh", "rm"),
        TranslationLanguagePreset("Rundi", "rn"),
        TranslationLanguagePreset("Russian", "ru"),
        TranslationLanguagePreset("Samoan", "sm"),
        TranslationLanguagePreset("Sango", "sg"),
        TranslationLanguagePreset("Sanskrit", "sa"),
        TranslationLanguagePreset("Sardinian", "sc"),
        TranslationLanguagePreset("Scottish Gaelic", "gd"),
        TranslationLanguagePreset("Serbian", "sr"),
        TranslationLanguagePreset("Serbo-Croatian", "sh"),
        TranslationLanguagePreset("Shona", "sn"),
        TranslationLanguagePreset("Sichuan Yi", "ii"),
        TranslationLanguagePreset("Sindhi", "sd"),
        TranslationLanguagePreset("Sinhala", "si"),
        TranslationLanguagePreset("Slovak", "sk"),
        TranslationLanguagePreset("Slovenian", "sl"),
        TranslationLanguagePreset("Somali", "so"),
        TranslationLanguagePreset("South Ndebele", "nr"),
        TranslationLanguagePreset("Southern Sotho", "st"),
        TranslationLanguagePreset("Spanish", "es"),
        TranslationLanguagePreset("Sundanese", "su"),
        TranslationLanguagePreset("Swahili (macrolanguage)", "sw"),
        TranslationLanguagePreset("Swati", "ss"),
        TranslationLanguagePreset("Swedish", "sv"),
        TranslationLanguagePreset("Tagalog", "tl"),
        TranslationLanguagePreset("Tahitian", "ty"),
        TranslationLanguagePreset("Tajik", "tg"),
        TranslationLanguagePreset("Tamil", "ta"),
        TranslationLanguagePreset("Tatar", "tt"),
        TranslationLanguagePreset("Telugu", "te"),
        TranslationLanguagePreset("Thai", "th"),
        TranslationLanguagePreset("Tibetan", "bo"),
        TranslationLanguagePreset("Tigrinya", "ti"),
        TranslationLanguagePreset("Tonga (Tonga Islands)", "to"),
        TranslationLanguagePreset("Tsonga", "ts"),
        TranslationLanguagePreset("Tswana", "tn"),
        TranslationLanguagePreset("Turkish", "tr"),
        TranslationLanguagePreset("Turkmen", "tk"),
        TranslationLanguagePreset("Twi", "tw"),
        TranslationLanguagePreset("Uighur", "ug"),
        TranslationLanguagePreset("Ukrainian", "uk"),
        TranslationLanguagePreset("Urdu", "ur"),
        TranslationLanguagePreset("Uzbek", "uz"),
        TranslationLanguagePreset("Venda", "ve"),
        TranslationLanguagePreset("Vietnamese", "vi"),
        TranslationLanguagePreset("Volapuk", "vo"),
        TranslationLanguagePreset("Walloon", "wa"),
        TranslationLanguagePreset("Welsh", "cy"),
        TranslationLanguagePreset("Western Frisian", "fy"),
        TranslationLanguagePreset("Wolof", "wo"),
        TranslationLanguagePreset("Xhosa", "xh"),
        TranslationLanguagePreset("Yiddish", "yi"),
        TranslationLanguagePreset("Yoruba", "yo"),
        TranslationLanguagePreset("Zhuang", "za"),
        TranslationLanguagePreset("Zulu", "zu"),
    )

    // The desktop dialog sorts its preset choices alphabetically by
    // the "Name (code)" display string before showing them.
    fun presetsForDisplay(): List<TranslationLanguagePreset> =
        PRESETS.sortedBy { it.displayLabel }

    // Exact preset for a stored code; the desktop code-to-label map is
    // keyed by the lowercased code, so matching is case-insensitive
    // (a stored "pt-br" still finds Portuguese (Brazil), pt-BR).
    fun presetForCode(code: String): TranslationLanguagePreset? =
        PRESETS.firstOrNull { it.code.equals(code.trim(), ignoreCase = true) }

    // Port of the desktop _translation_language_code_from_ui: turns
    // what the user picked or typed in the target language control
    // into the code that is stored and sent to the service.
    //   - blank reads as "en" (the desktop and stored default);
    //   - a preset name ("Spanish") or its display label
    //     ("Spanish (es)") resolves to that preset's code;
    //   - any other "Label (code)" text resolves to the code in
    //     the trailing parentheses;
    //   - anything else (a plain code like "es" or "pt-BR", or a
    //     free-text value with no preset) passes through unchanged,
    //     trimmed, so previously stored free-text values keep working.
    fun codeFromUiText(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return "en"
        PRESETS.firstOrNull { it.name == value }?.let { return it.code }
        PRESETS.firstOrNull { it.name.equals(value, ignoreCase = true) }?.let { return it.code }
        if (value.endsWith(")") && "(" in value) {
            val maybe = value.substring(value.lastIndexOf('(') + 1, value.length - 1).trim()
            if (maybe.isNotEmpty()) return maybe
        }
        return value
    }
}
