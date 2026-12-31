package com.svoemesto.karaokeweb.services

import com.svoemesto.karaokeapp.model.PriceTariff
import com.svoemesto.karaokeapp.model.PromoRule
import com.svoemesto.karaokeapp.model.SiteUser
import com.svoemesto.karaokeapp.services.DB_LOCAL_POSTGRES_USER
import com.svoemesto.karaokeapp.services.DB_LOCAL_POSTGRES_PASSWORD
import com.svoemesto.karaokeapp.services.DB_REMOTE_HOST
import com.svoemesto.karaokeapp.services.DB_REMOTE_PORT
import com.svoemesto.karaokeapp.services.DB_SERVER_POSTGRES_USER
import com.svoemesto.karaokeapp.services.DB_SERVER_POSTGRES_PASSWORD
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.StorageApiClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.sql.Timestamp
import java.time.ZonedDateTime

/**
 * Ветка промо-правила TYPE_PROMO_PERIOD_PERCENT (KARAOKE-489, FR-008/FR-009): скидка
 * пользователям, зарегистрированным в окне акции, на ПЕРВУЮ покупку в окне validFrom/validTo.
 *
 * Тест не ходит в живую БД: счётчик оплаченных подписок заглушается швом
 * [PriceService.paidSubscriptionCount] (подкласс сервиса), тариф — моком; глобалы БД
 * инициализируются KaraokeWebTestEnv.init() (прецедент SubscriptionFulfillmentServiceTest).
 *
 * @see specs/823-new-year-promo/contracts/promo-rule-bridge.md
 */
class PriceServicePromoPeriodTest {
    companion object {
        // Глобалы БД (SiteUser/PromoRule читают WORKING_DATABASE лениво) — иначе clinit
        // падает до обращения к БД (прецедент SubscriptionFulfillmentServiceTest.setUpEnv):
        // модели karaoke-app в конструкторе тянут lateinit-глобалы karaoke-app.
        @JvmStatic
        @BeforeAll
        fun initEnv() {
            KaraokeWebTestEnv.init()
            DB_LOCAL_POSTGRES_USER = "test"
            DB_LOCAL_POSTGRES_PASSWORD = "test"
            DB_SERVER_POSTGRES_USER = "test"
            DB_SERVER_POSTGRES_PASSWORD = "test"
            DB_REMOTE_HOST = "localhost"
            DB_REMOTE_PORT = "5432"
            KSS_APP = Mockito.mock(KaraokeStorageService::class.java)
            SAC_APP = Mockito.mock(StorageApiClient::class.java)
        }
    }

    private val service = PriceService()
    private val tariff = Mockito.mock(PriceTariff::class.java)

    init {
        // Мок-тариф без заглушки отдаёт null в scope — шов paidSubscriptionCount требует
        // non-null; акция моста appliesTo=SITE.
        Mockito.`when`(tariff.scope).thenReturn("SITE")
    }

    private fun rule(paramsJson: String): PromoRule {
        val rule = PromoRule()
        rule.type = PromoRule.TYPE_PROMO_PERIOD_PERCENT
        rule.paramsJson = paramsJson
        rule.appliesTo = PromoRule.APPLIES_SITE
        rule.isActive = true
        return rule
    }

    /** Пользователь с createdAt в заданном московском моменте (TZ-независимо). */
    private fun userRegisteredAt(moscowMoment: ZonedDateTime): SiteUser {
        val user = SiteUser()
        user.id = 1L
        user.createdAt = Timestamp.from(moscowMoment.toInstant())
        return user
    }

    private val database = Mockito.mock(com.svoemesto.karaokeapp.KaraokeConnection::class.java)
    private val storageService = Mockito.mock(com.svoemesto.karaokeapp.services.KaraokeStorageService::class.java)
    private val storageApiClient = Mockito.mock(com.svoemesto.karaokeapp.services.StorageApiClient::class.java)

    private val windowParams =
        """{"registeredFrom":"2026-12-31T00:00:00","registeredTo":"2027-01-12T23:59:59","percent":30,"firstPurchaseOnly":false}"""

    @Test
    fun `зарегистрирован в окне акции — скидка 30`() {
        val user = userRegisteredAt(ZonedDateTime.of(2026, 12, 31, 10, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE))

        val percent = service.discountPercentFor(rule(windowParams), tariff, user, database, storageService, storageApiClient)

        assertEquals(30.0, percent, "регистрация в периоде акции даёт 30%")
    }

    @Test
    fun `зарегистрирован вне окна акции — скидка не применяется`() {
        val user = userRegisteredAt(ZonedDateTime.of(2026, 10, 1, 10, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE))

        val percent = service.discountPercentFor(rule(windowParams), tariff, user, database, storageService, storageApiClient)

        assertEquals(0.0, percent, "регистрация вне периода акции — обычная цена")
    }

    @Test
    fun `границы окна включительны`() {
        val fromMoment = ZonedDateTime.of(2026, 12, 31, 0, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE)
        val toMoment = ZonedDateTime.of(2027, 1, 12, 23, 59, 59, 0, CatalogFreeAccess.MOSCOW_ZONE)

        assertEquals(30.0, service.discountPercentFor(rule(windowParams), tariff, userRegisteredAt(fromMoment), database, storageService, storageApiClient))
        assertEquals(30.0, service.discountPercentFor(rule(windowParams), tariff, userRegisteredAt(toMoment), database, storageService, storageApiClient))
    }

    @Test
    fun `битое или отсутствующее окно регистрации — скидка не применяется`() {
        val user = userRegisteredAt(ZonedDateTime.of(2026, 12, 31, 10, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE))
        val broken = """{"registeredFrom":"не дата","percent":30}"""
        val missing = """{"percent":30}"""

        assertEquals(0.0, service.discountPercentFor(rule(broken), tariff, user, database, storageService, storageApiClient))
        assertEquals(0.0, service.discountPercentFor(rule(missing), tariff, user, database, storageService, storageApiClient))
    }

    @Test
    fun `firstPurchaseOnly — только первая покупка`() {
        val user = userRegisteredAt(ZonedDateTime.of(2026, 12, 31, 10, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE))
        val params =
            """{"registeredFrom":"2026-12-31T00:00:00","registeredTo":"2027-01-12T23:59:59","percent":30,"firstPurchaseOnly":true}"""

        // Первая покупка: оплаченных подписок нет — скидка применяется.
        val firstPurchaseService = serviceWithPaidCount(0)
        assertEquals(30.0, firstPurchaseService.discountPercentFor(rule(params), tariff, user, database, storageService, storageApiClient))

        // Не первая покупка: уже есть оплаченная подписка — скидка не применяется.
        val repeatPurchaseService = serviceWithPaidCount(1)
        assertEquals(0.0, repeatPurchaseService.discountPercentFor(rule(params), tariff, user, database, storageService, storageApiClient))
    }

    /** Сервис с подменённым счётчиком оплаченных подписок (шов paidSubscriptionCount). */
    private fun serviceWithPaidCount(paidCount: Int): PriceService =
        object : PriceService() {
            override fun paidSubscriptionCount(
                siteUserId: Long,
                scope: String,
                database: KaraokeConnection,
                storageService: KaraokeStorageService,
                storageApiClient: StorageApiClient,
            ): Int = paidCount
        }

    @Test
    fun `нулевой percent — скидка не применяется`() {
        val user = userRegisteredAt(ZonedDateTime.of(2026, 12, 31, 10, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE))
        val params = """{"registeredFrom":"2026-12-31T00:00:00","registeredTo":"2027-01-12T23:59:59","percent":0}"""

        assertEquals(0.0, service.discountPercentFor(rule(params), tariff, user, database, storageService, storageApiClient))
    }
}
