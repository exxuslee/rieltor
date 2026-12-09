package com.rieltor.infrastructure.database.mapper

import com.rieltor.domain.model.ListingStatus
import com.rieltor.domain.model.SourcePhoto
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.model.IncomingEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CatalogListingMapperTest {
    private val mapper = CatalogListingMapper()
    private val catalogRow = AdEntity(
        chatId = -1, messageId = 1, adId = "programs", messageThreadId = 0,
        sourceRevision = "test", timestamp = 0,
        title = "ЖК Синергія Сіті", price = 91000, currency = "USD",
        primeParams = """{"details":["Площа 39 м","Поверх 5","Державні програми:","ЄОселя ВПОПостанови#Сертифікат"]}""",
        description = "Держ. програми: так\nВаучер\nТепла підлога",
        governmentPrograms = """["EOSELIA","CERTIFICATE","POSTANOVA"]""",
    )

    @Test
    fun `catalog caption shows programs only in their separate section`() {
        val message = mapper.toMessage(catalogRow, "066-372-71-02")

        assertEquals("єОселя, Сертифікат, Постанова", message.governmentPrograms)
        assertEquals(listOf("Площа 39 м", "Поверх 5"), message.keyParameters)
        assertEquals(listOf("Тепла підлога"), message.additionalParameters)
    }

    @Test
    fun `removes hyphenated government programs from legacy details`() {
        val message = mapper.toMessage(catalogRow.copy(
            primeParams = """{"details":["Площа 39 м","Держ-Програми Так"]}""",
            description = "Держ — Програми Так\nТепла підлога",
        ), "066-372-71-02")
        assertEquals("єОселя, Сертифікат, Постанова", message.governmentPrograms)
        assertEquals(listOf("Площа 39 м"), message.keyParameters)
        assertEquals(listOf("Тепла підлога"), message.additionalParameters)
    }

    @Test
    fun `preserves program details when there is no separate section`() {
        val message = mapper.toMessage(catalogRow.copy(governmentPrograms = "[]"), "066-372-71-02")

        assertContains(message.keyParameters, "Державні програми:")
        assertContains(message.keyParameters, "ЄОселя ВПОПостанови#Сертифікат")
        assertContains(message.additionalParameters, "Ваучер")
        assertEquals(null, message.governmentPrograms)
    }

    @Test
    fun `removes program lines inside a multiline parameter preserving other lines`() {
        val multiline = catalogRow.copy(primeParams = """{"details":["Площа 39 м\nДержавні програми:\nЄОселя\nПоверх 5"]}""")
        val message = mapper.toMessage(multiline, "066-372-71-02")

        assertEquals(listOf("Площа 39 м", "Поверх 5"), message.keyParameters)
    }

    @Test
    fun `all programs yes is shown as the complete list without duplicate legacy details`() {
        val row = parse(baseListing("Всі програми ТАК"))
        assertEquals(ALL_PROGRAMS_JSON, row.governmentPrograms)

        val message = mapper.toMessage(row.copy(
            primeParams = """{"details":["Площа 39 м","Всі програми ТАК"]}""",
        ), "050-000-00-00")
        assertEquals("єОселя, Ваучер, Сертифікат, Постанова", message.governmentPrograms)
        assertEquals(listOf("Площа 39 м"), message.keyParameters)
    }

    @Test
    fun `maps stored catalog fields and the configured public phone`() {
        val message = mapper.toMessage(catalogRow.copy(
            address = "вул. Прикладна, 2", tags = """["#квартира","#Ірпінь"]""",
            governmentPrograms = """["EOSELIA","VOUCHER","CERTIFICATE","POSTANOVA"]""",
        ), "050-000-00-00")

        assertEquals(catalogRow.title, message.title)
        assertEquals("91000 USD", message.price)
        assertEquals("вул. Прикладна, 2", message.address)
        assertEquals(listOf("#квартира", "#Ірпінь"), message.hashtags)
        assertEquals("єОселя, Ваучер, Сертифікат, Постанова", message.governmentPrograms)
        assertEquals("050-000-00-00", message.phone)
        assertEquals(null, message.registration)
    }

    @Test
    fun `rebuilds legacy descriptions while keeping stored title price and parameters`() {
        val message = mapper.toMessage(catalogRow.copy(
            rawText = """
                Квартира з ремонтом
                Площа 44 м2
                Новий ремонт
                Диск
                https://drive.google.com/drive/folders/example
                Ціна 50000$
                Комісія 5%/2
                0991234567 Контакт
            """.trimIndent(),
            description = "Застарілий опис з комісією",
        ), "050-000-00-00")

        assertEquals(listOf("Новий ремонт"), message.additionalParameters)
        assertEquals(catalogRow.title, message.title)
        assertEquals("91000 USD", message.price)
        assertEquals(listOf("Площа 39 м", "Поверх 5"), message.keyParameters)
        assertEquals("050-000-00-00", message.phone)
    }

    @Test
    fun `falls back to saved description if the source has no public content`() {
        val message = mapper.toMessage(catalogRow.copy(rawText = "0991234567 Контакт"), "066-372-71-02")

        assertEquals(listOf("Тепла підлога"), message.additionalParameters)
    }

    @Test
    fun `does not restore stale description when the prepared description is empty`() {
        val message = mapper.toMessage(catalogRow.copy(rawText = "Квартира\nЦіна 50000$"), "066-372-71-02")

        assertEquals(emptyList(), message.additionalParameters)
    }

    @Test
    fun `keeps source program details when the catalog has no separate program section`() {
        val message = mapper.toMessage(catalogRow.copy(
            rawText = "Квартира\nДерж. програми: так\nВаучер\nЦіна 50000$",
            governmentPrograms = "[]",
        ), "066-372-71-02")

        assertEquals(listOf("Ваучер"), message.additionalParameters)
        assertEquals(null, message.governmentPrograms)
    }

    @Test
    fun `rejects a catalog listing without a price before publication`() {
        assertFailsWith<IllegalArgumentException> {
            mapper.toMessage(catalogRow.copy(price = null), "066-372-71-02")
        }
    }

    @Test fun `extracts exact price and programs without inventing eligibility`() {
        val text = "Ірпінь\n2 кімнатна квартира\nЦіна: 82 000,50 USD\nПлоща: 64 м²\nєОселя\nСертифікат не розглядаємо\nhttps://drive.google.com/drive/folders/example"
        val row = IncomingEntity(chatId = -1, messageId = 1, messageThreadId = 2, rawText = text, sourceCreatedAt = 0, contentHash = "h", verifyAfter = 0)
        val result = CatalogListingMapper().fromIncoming(row, "APARTMENT 2", 1)
        assertEquals(82_001, result.price)
        assertEquals(ListingStatus.Active, result.status)
        assertEquals("[\"EOSELIA\"]", result.governmentPrograms)
        assertEquals(64.0, result.areaM2)
        assertEquals(ListingStatus.NeedsReview, CatalogListingMapper().fromIncoming(row, null, 1).status)
    }

    @Test fun `takes apartment room count from configured topic type`() {
        val text = "Ірпінь\nКвартира з ремонтом\nЦіна: 70 000 USD\nПлоща: 48 м²\nhttps://drive.google.com/drive/folders/example"
        val row = IncomingEntity(chatId = -1, messageId = 2, messageThreadId = 3, rawText = text, sourceCreatedAt = 0, contentHash = "h", verifyAfter = 0)

        val result = CatalogListingMapper().fromIncoming(row, "APARTMENT 3+", 1)

        assertEquals(3, result.rooms)
        assertEquals(ListingStatus.Active, result.status)
    }

    @Test fun `uses other location when city is not specified`() {
        val text = "ЖК Сенсація\nКвартира з ремонтом\nЦіна: 35 000 USD\nПлоща: 24 м²\nhttps://drive.google.com/drive/folders/example"
        val row = IncomingEntity(chatId = -1, messageId = 3, messageThreadId = 4, rawText = text, sourceCreatedAt = 0, contentHash = "h", verifyAfter = 0)

        val result = CatalogListingMapper().fromIncoming(row, "APARTMENT 1", 1)

        assertEquals("OTHER", result.location)
        assertEquals(ListingStatus.Active, result.status)
    }

    @Test fun `recognizes the additional catalog locations`() {
        mapOf(
            "Стоянка" to "STOYANKA",
            "Гореничі" to "HORENYCHI",
            "с. Горенка" to "HORENKA",
            "у Горенці" to "HORENKA",
            "Михайлівка-Рубежівка" to "MYKHAILIVKA_RUBEZHIVKA",
            "Білогородка" to "BILOHORODKA",
            "Дмитрівка" to "DMYTRIVKA",
            "Немішаєве" to "NEMISHAIEVE",
            "у Немішаєвому" to "NEMISHAIEVE",
            "Немешаево" to "NEMISHAIEVE",
            "Шевченкове" to "SHEVCHENKOVE",
            "у Шевченковому" to "SHEVCHENKOVE",
            "Шевченково" to "SHEVCHENKOVE",
            "Блиставиця" to "BLYSTAVYTSIA",
            "у Блиставиці" to "BLYSTAVYTSIA",
            "Блиставица" to "BLYSTAVYTSIA",
        ).forEach { (location, code) ->
            assertEquals(code, parse(baseListing().replace("Ірпінь", location)).location, location)
        }
    }

    @Test fun `recognizes unlabeled price and bargain from real listing wording`() {
        val result = parse("""
            Ірпінь
            ЖК Контраст
            2кк з якісним ремонтом
            77,3 м2
            150000${'$'}(можливий торг)
            Всі держпрограми -Так.
            https://drive.google.com/drive/folders/example
        """.trimIndent())

        assertEquals(150_000, result.price)
        assertEquals(ListingStatus.Active, result.status)
        assertEquals(ALL_PROGRAMS_JSON, result.governmentPrograms)
        assertEquals("Торг", Json.parseToJsonElement(result.secondaryParams).jsonObject["bargain"]?.jsonPrimitive?.content)
    }

    @Test fun `extracts unlabeled area with a square-meter unit from database examples`() {
        mapOf(
            "5 /15 поверх 54 м2" to 54.0,
            "• 85 м², • 3 сотки" to 85.0,
            "41,6м2 з гардеробом 6/9 поверх" to 41.6,
        ).forEach { (details, expectedArea) ->
            assertEquals(expectedArea, parse(baseListing(details)).areaM2, details)
        }
    }

    @Test fun `does not use a price per square meter as the property area`() {
        assertEquals(null, parse(baseListing("Право власності 500 грн м2")).areaM2)
    }

    @Test fun `prefers new price and ignores commission and storage price`() {
        val result = parse("""
            Буча
            2к квартира з ремонтом
            Ціна 80 000${'$'}
            Нова ціна 79000${'$'} торг (4000${'$'}/2)
            Є кладова 2,7м2 ціна 3000${'$'}
            https://drive.google.com/drive/folders/example
        """.trimIndent())

        assertEquals(79_000, result.price)
        assertEquals(ListingStatus.Active, result.status)
    }

    @Test fun `recognizes standalone price while ignoring discount amount`() {
        val result = parse("""
            Ірпінь
            2к квартира
            Зниження ціни -500${'$'}
            131 000${'$'} (5%/2)
            https://drive.google.com/drive/folders/example
        """.trimIndent())

        assertEquals(131_000, result.price)
        assertEquals(ListingStatus.Active, result.status)
    }

    @Test fun `supports common price spellings from supplied listings`() {
        mapOf(
            "Ціна - 100.000${'$'} (5/2)" to 100_000L,
            "Ціна:115.500${'$'} (5500${'$'}/2)" to 115_500L,
            "83000${'$'} (4000/2)" to 83_000L,
            "Ціна 75000${'$'} (комісія 4000/2)" to 75_000L,
            "Вартість 100000${'$'} (комісія 5%/2)" to 100_000L,
        ).forEach { (priceLine, expected) ->
            val result = parse(baseListing(priceLine = priceLine))
            assertEquals(expected, result.price, priceLine)
            assertEquals(ListingStatus.Active, result.status, priceLine)
        }
    }

    @Test fun `uses last ordinary price when listing contains a price reduction`() {
        val result = parse(baseListing(priceLine = "Ціна 69000${'$'}\nЦіна 65000${'$'}"))

        assertEquals(65_000, result.price)
    }

    @Test fun `does not enable government programs without an explicit indication`() {
        assertEquals("[]", parse(baseListing()).governmentPrograms)
        assertEquals("[]", parse(baseListing("Державні програми:")).governmentPrograms)
        assertEquals("[]", parse(baseListing("Сертифікат не розглядаємо")).governmentPrograms)
    }

    @Test fun `enables every government program when explicitly accepted`() {
        assertEquals(ALL_PROGRAMS_JSON, parse(baseListing("Держпрограми обговорюються")).governmentPrograms)
        assertEquals(ALL_PROGRAMS_JSON, parse(baseListing("Всі державні програми!!")).governmentPrograms)
    }

    @Test fun `explicit program list does not invent omitted programs`() {
        assertEquals(
            "[\"VOUCHER\",\"CERTIFICATE\"]",
            parse(baseListing("Сертифікат, ваучер - так")).governmentPrograms,
        )
        assertEquals(
            "[\"VOUCHER\",\"CERTIFICATE\",\"POSTANOVA\"]",
            parse(baseListing("#Ваучер #Сертифікат #Постанова")).governmentPrograms,
        )
    }

    @Test fun `a telegram post with photos is valid without a google drive link`() {
        val text = "Ірпінь\n2к квартира\nЦіна 100000${'$'}"
        val photos = Json.encodeToString(listOf(SourcePhoto("remote-1", "unique-1", 1280, 960)))

        assertEquals(ListingStatus.Active, parse(text, sourcePhotos = photos).status)
        assertEquals(ListingStatus.NeedsReview, parse(text).status)
    }

    private fun parse(text: String, sourcePhotos: String = "[]") = CatalogListingMapper().fromIncoming(
        IncomingEntity(
            chatId = -1, messageId = 10, messageThreadId = 20, rawText = text,
            sourceCreatedAt = 0, contentHash = "h", verifyAfter = 0, sourcePhotos = sourcePhotos,
        ),
        "APARTMENT 2", 1,
    )

    private fun baseListing(programs: String? = null, priceLine: String = "Ціна 100000${'$'}") = buildList {
        add("Ірпінь")
        add("2к квартира")
        add(priceLine)
        programs?.let(::add)
        add("https://drive.google.com/drive/folders/example")
    }.joinToString("\n")

    private companion object {
        const val ALL_PROGRAMS_JSON = "[\"EOSELIA\",\"VOUCHER\",\"CERTIFICATE\",\"POSTANOVA\"]"
    }
}
