package com.svoemesto.karaokeweb.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.model.PriceTariff
import com.svoemesto.karaokeapp.model.PromoRule
import com.svoemesto.karaokeapp.model.SiteUser
import com.svoemesto.karaokeapp.model.Subscription
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.StorageApiClient
import org.springframework.stereotype.Service
import java.time.LocalDateTime
import java.util.concurrent.locks.ReentrantLock

/**
 * Расчёт итоговой цены тарифа с учётом активных акций (tbl_promo_rules). Единственный source of
 * truth для цены — вызывается и на GET /price (для показа пользователю), и заново внутри
 * POST /create (сервер никогда не доверяет цене, присланной клиентом, см. план, Verification).
 *
 * Побеждает акция с наибольшим priority среди применимых (первая подходящая в отсортированном
 * списке) — не суммируем несколько акций одновременно, чтобы не пришлось разбираться в порядке
 * начисления процентов.
 */

/**
 * Сервис для price .
 *
 * @see archive/docs/features/async-process-queue.md
 */
@Service
// open — шов для юнит-теста PriceServicePromoPeriodTest (переопределяет paidSubscriptionCount);
// поведение по умолчанию не меняется (прецедент: open-класс CatalogFreeAccess, KARAOKE-489).
open class PriceService {
    data class PriceResult(
        val base: Double,
        val discount: Double,
        val final: Double,
        val promoApplied: String?,
        // >0, если сверху была применена ещё и постоянная персональная скидка пользователя
        // (SiteUser.personalDiscountPercent) — суммируется поверх любой акции, не конкурирует с ней.
        val personalDiscountPercent: Double = 0.0,
    )

    private val objectMapper = ObjectMapper()

    /**
     * Полосы блокировок выдачи порядкового номера для `TYPE_NTH_FREE` (аудит BR-005, OpenProject #378).
     *
     * `countPaid(...) + 1` без блокировки — это check-then-act: два параллельных
     * `POST /account/subscription/create` одного пользователя читают один и тот же `countPaid`,
     * оба получают номер, кратный `n`, и оба получают 100% скидку (ветка нулевой цены сразу
     * ставит `PAID` без платежа) — залп из K запросов на границе акции давал K бесплатных
     * подписок вместо одной. Блокировка сериализует «расчёт номера → создание подписки →
     * фиксацию `PAID`» для пары (пользователь, scope), поэтому второй запрос читает уже
     * увеличенный `countPaid`.
     *
     * Фиксированный набор полос (а не карта на пользователя) — чтобы сама защита не стала
     * источником неограниченного роста памяти. Ключ полосы — `userId:scope`, поэтому разные
     * пользователи и разные scope почти всегда работают параллельно.
     */
    private val ordinalLocks = Array(ORDINAL_LOCK_STRIPES) { ReentrantLock() }

    /**
     * Выполняет [block] под блокировкой выдачи порядкового номера для (пользователя, scope).
     *
     * Вызывать вокруг пары «[computePrice] → создание подписки → фиксация `PAID`»: только тогда
     * порядковый номер и его «занятие» атомарны. Одиночная блокировка вокруг самого расчёта
     * бесполезна — между расчётом и записью `PAID` остаётся окно гонки.
     *
     * Ограничение: блокировка внутрипроцессная. `karaoke-web` развёрнут одним инстансом
     * (см. KDoc `PublicVkIdAuthController`), поэтому в проде этого достаточно; при
     * горизонтальном масштабировании нужен уникальный индекс в БД `(site_user_id, scope, ordinal)`
     * либо строка-счётчик с `SELECT … FOR UPDATE` — это решение владельца (меняет схему БД).
     */
    fun <T> withOrdinalLock(
        userId: Long,
        scope: String,
        block: () -> T,
    ): T {
        val lock = ordinalLocks[Math.floorMod("$userId:$scope".hashCode(), ORDINAL_LOCK_STRIPES)]
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    fun computePrice(
        tariff: PriceTariff,
        user: SiteUser,
        database: KaraokeConnection,
        storageService: KaraokeStorageService,
        storageApiClient: StorageApiClient,
        // Порядковый номер ЭТОЙ покупки для TYPE_NTH_FREE. null (по умолчанию, одиночная покупка) —
        // считаем как раньше, countPaid+1. Корзина передаёт явный номер позиции в заказе (см.
        // computeCartPrice), чтобы не пересчитывать countPaid на каждую позицию отдельно.
        ordinalOverride: Int? = null,
    ): PriceResult {
        val base = tariff.priceRub
        val rules =
            PromoRule
                .loadActive(database, storageService, storageApiClient)
                .filter { it.appliesToScope(tariff.scope) }
                .sortedByDescending { it.priority }

        for (rule in rules) {
            val percent = discountPercentFor(rule, tariff, user, database, storageService, storageApiClient, ordinalOverride)
            if (percent > 0.0) {
                val discount = (base * percent / 100.0).coerceIn(0.0, base)
                val final = (base - discount).coerceAtLeast(0.0)
                return applyPersonalDiscount(base, discount, final, rule.name, user)
            }
        }
        return applyPersonalDiscount(base, 0.0, base, null, user)
    }

    // Постоянная персональная скидка пользователя (SiteUser.personalDiscountPercent, выставляется
    // вручную админом) — суммируется поверх РЕЗУЛЬТАТА любой акции (или базовой цены, если акций не
    // было), а не конкурирует с ними как ещё одно правило. Применяется к любому заказу без исключений.
    private fun applyPersonalDiscount(
        base: Double,
        discountSoFar: Double,
        finalSoFar: Double,
        promoName: String?,
        user: SiteUser,
    ): PriceResult {
        val personalPercent = user.personalDiscountPercent.coerceIn(0.0, 100.0)
        if (personalPercent <= 0.0) return PriceResult(base, discountSoFar, finalSoFar, promoName, 0.0)
        val finalAfterPersonal = (finalSoFar * (1.0 - personalPercent / 100.0)).coerceAtLeast(0.0)
        return PriceResult(base, base - finalAfterPersonal, finalAfterPersonal, promoName, personalPercent)
    }

    // Цена корзины «Корзина»: список позиций (по одной на песню, в порядке добавления). Один результат
    // на каждую позицию, а не общая скидка на сумму, — нужно для fiscal-чека ЮKassa (54-ФЗ: у каждой
    // позиции чека своя цена, сумма позиций обязана совпасть с суммой платежа).
    //
    // Приоритет: если найдена активная CART_BULK_PERCENT-акция, применимая по количеству позиций в этом
    // заказе — она побеждает целиком (как и одиночные акции, не суммируются) и скидывает процент с КАЖДОЙ
    // позиции. Иначе — каждая позиция считается независимо через computePrice, включая генерализованный
    // NTH_FREE (порядковый номер растёт по всем покупкам пользователя, начиная с текущего countPaid+1).
    fun computeCartPrice(
        tariff: PriceTariff,
        cartSize: Int,
        user: SiteUser,
        database: KaraokeConnection,
        storageService: KaraokeStorageService,
        storageApiClient: StorageApiClient,
    ): List<PriceResult> {
        if (cartSize <= 0) return emptyList()
        val base = tariff.priceRub
        val rules =
            PromoRule
                .loadActive(database, storageService, storageApiClient)
                .filter { it.appliesToScope(tariff.scope) }
                .sortedByDescending { it.priority }

        val bulkRule =
            rules.firstOrNull {
                it.type == PromoRule.TYPE_CART_BULK_PERCENT && cartSize >= asInt(params(it)["minQty"], Int.MAX_VALUE)
            }
        if (bulkRule != null) {
            val percent = asDouble(params(bulkRule)["percent"])
            val discount = (base * percent / 100.0).coerceIn(0.0, base)
            val final = (base - discount).coerceAtLeast(0.0)
            return List(cartSize) { applyPersonalDiscount(base, discount, final, bulkRule.name, user) }
        }

        val startOrdinal = Subscription.countPaid(user.id, tariff.scope, database, storageService, storageApiClient)
        return (1..cartSize).map { i ->
            computePrice(tariff, user, database, storageService, storageApiClient, ordinalOverride = startOrdinal + i)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun params(rule: PromoRule): Map<String, Any?> =
        try {
            objectMapper.readValue(rule.paramsJson, Map::class.java) as Map<String, Any?>
        } catch (e: Exception) {
            emptyMap()
        }

    private fun asDouble(
        v: Any?,
        default: Double = 0.0,
    ): Double =
        when (v) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull() ?: default
            else -> default
        }

    private fun asInt(
        v: Any?,
        default: Int = 0,
    ): Int =
        when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }

    @Suppress("UNCHECKED_CAST")
    private fun asIntList(v: Any?): List<Int> = (v as? List<Any?>)?.mapNotNull { asInt(it, -1).takeIf { n -> n >= 0 } } ?: emptyList()

    private fun asBoolean(
        v: Any?,
        default: Boolean = false,
    ): Boolean =
        when (v) {
            is Boolean -> v
            is String -> v.trim().let { s -> s.equals("true", ignoreCase = true) || s == "1" }
            is Number -> v.toInt() != 0
            else -> default
        }

    // internal (не private) — шов для юнит-теста PriceServicePromoPeriodTest (прецедент:
    // internal-функции в тестях того же модуля, karaoke-app ToolsTest).
    internal fun discountPercentFor(
        rule: PromoRule,
        tariff: PriceTariff,
        user: SiteUser,
        database: KaraokeConnection,
        storageService: KaraokeStorageService,
        storageApiClient: StorageApiClient,
        ordinalOverride: Int? = null,
    ): Double {
        val p = params(rule)
        return when (rule.type) {
            PromoRule.TYPE_FLAT_PERCENT -> asDouble(p["percent"])

            // Скидка % пользователям младше N часов с момента регистрации.
            PromoRule.TYPE_NEW_USER_PERCENT -> {
                val hours = asDouble(p["hoursAfterRegistration"], 24.0)
                val ageMs = System.currentTimeMillis() - user.createdAt.time
                if (ageMs in 0..(hours * 3600_000).toLong()) asDouble(p["percent"]) else 0.0
            }

            // Каждая N-я ОПЛАЧЕННАЯ подписка (в рамках scope) — бесплатно (100% скидка).
            PromoRule.TYPE_NTH_FREE -> {
                val n = asInt(p["n"], 0)
                if (n <= 0) {
                    0.0
                } else {
                    val ordinalOfThisOne =
                        ordinalOverride
                            ?: (Subscription.countPaid(user.id, tariff.scope, database, storageService, storageApiClient) + 1)
                    if (ordinalOfThisOne % n == 0) 100.0 else 0.0
                }
            }

            // "Счастливый час" — скидка % в указанных часах суток (0-23) и/или днях недели
            // (ISO-8601: 1=Пн..7=Вс). Пустой список часов/дней = ограничение не действует по этой оси.
            PromoRule.TYPE_HAPPY_HOUR -> {
                val hours = asIntList(p["hours"])
                val daysOfWeek = asIntList(p["daysOfWeek"])
                val now = LocalDateTime.now()
                val hourOk = hours.isEmpty() || now.hour in hours
                val dayOk = daysOfWeek.isEmpty() || now.dayOfWeek.value in daysOfWeek
                if (hourOk && dayOk) asDouble(p["percent"]) else 0.0
            }

            // Новогодняя акция, мост после акции (KARAOKE-489, FR-008/FR-009): скидка %
            // пользователям, зарегистрированным в окне акции (registeredFrom/registeredTo,
            // ISO-8601 Europe/Moscow), на ПЕРВУЮ покупку (firstPurchaseOnly). Окно применения
            // покупки проверяется штатно до входа в ветку (loadActive → isCurrentlyActive,
            // validFrom/validTo). Ordinal-lock BR-005 не нарушается — правило проходит через
            // штатный computePrice; personalDiscount суммируется поверх (applyPersonalDiscount).
            PromoRule.TYPE_PROMO_PERIOD_PERCENT -> {
                val percent = asDouble(p["percent"])
                if (percent <= 0.0 || !registeredInPromoPeriod(p, user)) return 0.0
                if (
                    asBoolean(p["firstPurchaseOnly"], true) &&
                    paidSubscriptionCount(user.id, tariff.scope, database, storageService, storageApiClient) > 0
                ) {
                    return 0.0
                }
                percent
            }

            else -> 0.0
        }
    }

    // internal open — шов для теста (счётчик оплаченных подписок; по умолчанию — живая БД).
    internal open fun paidSubscriptionCount(
        siteUserId: Long,
        scope: String,
        database: KaraokeConnection,
        storageService: KaraokeStorageService,
        storageApiClient: StorageApiClient,
    ): Int = Subscription.countPaid(siteUserId, scope, database, storageService, storageApiClient)

    // Зарегистрирован ли пользователь в окне акции? Даты params — ISO-8601 local в
    // Europe/Moscow; createdAt пользователя переводится в ту же таймзону. Границы включительны.
    private fun registeredInPromoPeriod(
        p: Map<String, Any?>,
        user: SiteUser,
    ): Boolean {
        val from = parseLocalDateTime(p["registeredFrom"]) ?: return false
        val to = parseLocalDateTime(p["registeredTo"]) ?: return false
        val createdAt =
            user.createdAt
                .toInstant()
                .atZone(CatalogFreeAccess.MOSCOW_ZONE)
                .toLocalDateTime()
        return !createdAt.isBefore(from) && !createdAt.isAfter(to)
    }

    private fun parseLocalDateTime(v: Any?): LocalDateTime? =
        when (v) {
            is String ->
                try {
                    LocalDateTime.parse(v.trim())
                } catch (e: Exception) {
                    null
                }
            else -> null
        }

    companion object {
        /** Число полос блокировки выдачи порядкового номера (степень двойки не обязательна). */
        private const val ORDINAL_LOCK_STRIPES = 64
    }
}
