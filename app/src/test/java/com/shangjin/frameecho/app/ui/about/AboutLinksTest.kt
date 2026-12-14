package com.shangjin.frameecho.app.ui.about

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class AboutLinksTest {
    @Test
    fun resolveAboutWebsiteLinks_chineseLocales_routeToChineseSiteAndPrivacy() {
        val chineseLocales =
            listOf(
                Locale.SIMPLIFIED_CHINESE,
                Locale.TRADITIONAL_CHINESE,
                Locale.forLanguageTag("zh"),
                Locale.forLanguageTag("zh-CN"),
                Locale.forLanguageTag("zh-HK"),
            )

        chineseLocales.forEach { locale ->
            val links = resolveAboutWebsiteLinks(locale)
            assertEquals("https://frameecho.shangjinyun.cn/", links.officialWebsiteUrl)
            assertEquals("frameecho.shangjinyun.cn", links.officialWebsiteLabel)
            assertEquals("https://frameecho.shangjinyun.cn/privacy", links.privacyPolicyUrl)
            assertEquals("frameecho.shangjinyun.cn/privacy", links.privacyPolicyLabel)
        }
    }

    @Test
    fun resolveAboutWebsiteLinks_nonChineseLocales_routeToEnglishSiteAndPrivacy() {
        val nonChineseLocales =
            listOf(
                Locale.ENGLISH,
                Locale.US,
                Locale.forLanguageTag("en"),
                Locale.forLanguageTag("es"),
                Locale.forLanguageTag("es-ES"),
                Locale.JAPANESE,
                Locale.forLanguageTag("ja"),
                Locale.FRENCH,
            )

        nonChineseLocales.forEach { locale ->
            val links = resolveAboutWebsiteLinks(locale)
            assertEquals("https://frameecho.shangjinyun.cn/en", links.officialWebsiteUrl)
            assertEquals("frameecho.shangjinyun.cn/en", links.officialWebsiteLabel)
            assertEquals("https://frameecho.shangjinyun.cn/privacy-en", links.privacyPolicyUrl)
            assertEquals("frameecho.shangjinyun.cn/privacy-en", links.privacyPolicyLabel)
        }
    }
}
