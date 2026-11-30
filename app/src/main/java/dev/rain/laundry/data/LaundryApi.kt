package dev.rain.laundry.data

import com.google.gson.*
import dev.rain.laundry.core.*
import dev.rain.laundry.diagnostics.DiagnosticDetail.*
import dev.rain.laundry.diagnostics.DiagnosticStatus
import dev.rain.laundry.diagnostics.DiagnosticOperation
import dev.rain.laundry.diagnostics.DiagnosticOperation.WATER_COMMAND_RESULT
import dev.rain.laundry.diagnostics.DiagnosticOperation.WATER_SETTLEMENT_RESULT
import dev.rain.laundry.diagnostics.DiagnosticOperation.WATER_START_RESULT
import dev.rain.laundry.diagnostics.DiagnosticOperation.WATER_STOP_RESULT
import dev.rain.laundry.diagnostics.DiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.concurrent.TimeUnit

class LaundryApi(
    private val token: () -> String,
    private val brand: String,
    private val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build(),
    private val baseUrl: HttpUrl = "https://userapi.qiekj.com/".toHttpUrl(),
    private val now: () -> Long = System::currentTimeMillis
) : PurchaseGateway, WaterGateway {
    companion object {
        private val ANONYMOUS_PATHS = setOf("common/sms/sendCode", "user/reg")
        val ALLOWED_PATHS = setOf("common/sms/sendCode", "user/reg", "goods/scan/v2", "goods/normal/details",
            "goods/normal/skus", "trade/preview/v4", "trade/create", "payChannelRoute/prePay",
            "pay/unify/prePay", "pay/unify/pay", "order/pay_status", "order/detail", "order/sync", "order/cancel", "appoint/checkMachineCanUse",
            "goods/water/unlock", "goods/water/sync", "goods/endWater", "machine/msg/sync",
            "payChannelRoute/afterPay", "payChannelRoute/addUserAfterPayChannel", "payChannelRoute/againPay", "order/afterPay/creating",
            "popup/shop", "alipay/isSign", "alipay/signUrl/pinpoint",
            "user/balance", "task/list", "signin/todaySignIn", "signin/signInAcList", "signin/doUserSignIn")
        private val PAYMENT_OPERATIONS = mapOf(
            "appoint/checkMachineCanUse" to "核对设备状态失败",
            "trade/preview/v4" to "核对洗衣金额失败",
            "trade/create" to "创建订单失败",
            "payChannelRoute/prePay" to "获取支付方式失败",
            "pay/unify/prePay" to "获取支付信息失败",
            "pay/unify/pay" to "余额付款未完成",
            "order/pay_status" to "查询付款状态失败",
            "order/detail" to "查询订单详情失败",
            "order/cancel" to "取消订单失败",
            "goods/water/unlock" to "启动饮水机失败",
            "goods/water/sync" to "查询饮水状态失败",
            "goods/endWater" to "结束用水未确认",
            "machine/msg/sync" to "查询启动指令失败",
            "payChannelRoute/afterPay" to "查询饮水支付方式失败",
            "payChannelRoute/addUserAfterPayChannel" to "选择饮水支付方式失败",
            "payChannelRoute/againPay" to "查询饮水账单支付方式失败",
            "order/afterPay/creating" to "查询饮水结算失败",
            "popup/shop" to "核对本设备免密授权要求失败",
            "alipay/isSign" to "查询支付宝免密签约状态失败",
            "alipay/signUrl/pinpoint" to "获取支付宝免密签约入口失败"
        )
    }

    suspend fun post(path: String, fields: Map<String, String>, risk: Pair<Device, LocationFix>? = null): JsonElement = withContext(Dispatchers.IO) {
        require(path in ALLOWED_PATHS) { "Unsupported business endpoint" }
        require(baseUrl.isHttps || baseUrl.host in setOf("localhost", "127.0.0.1"))
        val anonymous = path in ANONYMOUS_PATHS
        val authorization = if (anonymous) "" else token()
        val timestamp = now().toString()
        val form = FormBody.Builder().apply {
            fields.forEach { (key, value) -> add(key, value) }
            if (authorization.isNotEmpty()) add("token", authorization)
        }.build()
        val request = Request.Builder().url(baseUrl.newBuilder().addPathSegments(path).build())
            .header("Authorization", authorization).header("Version", WireProtocol.VERSION)
            .header("channel", WireProtocol.CHANNEL).header("phoneBrand", brand.filter { it.code in 32..126 })
            .header("deviceId", "").header("timestamp", timestamp)
            .header("sign", WireProtocol.sign("/$path", authorization, timestamp))
            .header("User-Agent", "QEUser/${WireProtocol.VERSION} (com.qiekj.user; build:294; Android; userChannel:android_app) OkHttp/4.12.0")
            .post(form)
        risk?.let { (device, fix) ->
            request.header("imei", device.imei).header("categoryCode", device.category)
                .header("lat", fix.latitude.toString()).header("lng", fix.longitude.toString())
                .header("orderRiskTimestamp", timestamp)
                .header("orderRiskSign", WireProtocol.riskSign("/$path", authorization, timestamp, device.imei, device.category, fix))
        }
        val started = System.nanoTime()
        var status = DiagnosticStatus.INVALID_RESPONSE
        var errorCode: Int? = null
        try {
            client.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    status = DiagnosticStatus.HTTP_ERROR
                    errorCode = response.code
                }
                if (response.code == 401 && !anonymous) throw SessionExpired()
                if (response.code == 403) throw BusinessRejected(403, "本次请求被平台拒绝，请稍后重试（403）", PAYMENT_OPERATIONS[path])
                if (!response.isSuccessful) throw ClientError("服务暂时不可用（${response.code}）")
                val body = response.body ?: throw ClientError("服务器没有返回内容")
                if (body.contentLength() > 2_000_000) throw ClientError("服务器返回内容过大")
                val source = body.source()
                if (source.request(2_000_001)) throw ClientError("服务器返回内容过大")
                val root = try { JsonParser.parseString(source.readUtf8()).asJsonObject }
                catch (_: Exception) { throw ClientError("服务器返回格式变化，暂时无法处理") }
                val code = root.text("code").toIntOrNull() ?: throw ClientError("服务器响应缺少有效状态码")
                if (code != 0) {
                    errorCode = code
                    val message = root.text("msg", "请求失败（$code）").take(180)
                    if (!anonymous && (code == 401 || message in setOf("未登录", "登录已过期", "登录失效", "请重新登录"))) throw SessionExpired()
                    if (code == 2128 && path == "goods/normal/skus") throw BusinessRejected(code, "此设备存在未支付订单，请先在原应用处理")
                    throw BusinessRejected(code, message, PAYMENT_OPERATIONS[path])
                }
                status = DiagnosticStatus.SUCCESS
                root.get("data") ?: JsonNull.INSTANCE
            }
        } catch (e: SessionExpired) {
            status = DiagnosticStatus.SESSION_EXPIRED
            throw e
        } catch (e: BusinessRejected) {
            // HTTP 403 and a platform rejection inside a successful HTTP response can share the same code.
            if (status != DiagnosticStatus.HTTP_ERROR) status = DiagnosticStatus.REJECTED
            errorCode = e.code
            throw e
        } catch (_: IOException) {
            status = DiagnosticStatus.NETWORK_ERROR
            throw NetworkUnavailable()
        } catch (e: CancellationException) {
            status = DiagnosticStatus.CANCELLED
            throw e
        } finally {
            diagnosticOperation(path)?.let { operation ->
                DiagnosticsLog.record(operation, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), errorCode)
            }
        }
    }

    suspend fun sendCode(phone: String) { post("common/sms/sendCode", mapOf("phone" to phone, "template" to "reg")) }
    suspend fun login(phone: String, code: String): String {
        val result = post("user/reg", mapOf("channel" to WireProtocol.CHANNEL, "phone" to phone, "verify" to code)).asJsonObject
        return result.text("token").takeIf { it.isNotBlank() } ?: throw ClientError("登录响应缺少会话信息")
    }
    suspend fun device(code: DeviceCode): Device {
        val (scan, detail) = deviceDetails(code)
        return laundryDevice(scan, detail)
    }
    suspend fun scanDevice(code: DeviceCode): ScannedDevice {
        val (scan, detail) = deviceDetails(code)
        return when (detail.text("categoryCode", scan.text("categoryCode"))) {
            "04" -> {
                val skus = post("goods/normal/skus", mapOf("goodsId" to detail.text("goodsId")))
                ScannedDevice.Water(WaterRules.device(detail, skus))
            }
            "02" -> ScannedDevice.Dryer(dryerDevice(scan, detail))
            else -> ScannedDevice.Laundry(laundryDevice(scan, detail))
        }
    }
    private suspend fun deviceDetails(code: DeviceCode): Pair<JsonObject, JsonObject> {
        val scan = post("goods/scan/v2", mapOf(code.key to code.value)).asJsonObject
        if (scan.text("jumpToAlipayFlag2") == "true") throw ClientError("此二维码需要通过支付宝扫码，请使用支付宝扫描原二维码")
        val scanId = scan.text("id").ifBlank { throw ClientError("设备识别响应缺少编号") }
        val detail = post("goods/normal/details", mapOf("goodsId" to scanId)).asJsonObject
        if (detail.text("goodsId").isBlank()) detail.addProperty("goodsId", scanId)
        if (detail.text("categoryCode").isBlank()) detail.addProperty("categoryCode", scan.text("categoryCode"))
        return scan to detail
    }
    private suspend fun laundryDevice(scan: JsonObject, detail: JsonObject): Device {
        val scanId = scan.text("id")
        val id = detail.text("goodsId", scanId).ifBlank { throw ClientError("设备详情缺少编号") }
        val category = detail.text("categoryCode", scan.text("categoryCode"))
        if (category !in setOf("00", "01")) throw ClientError("当前版本仅支持洗衣机和洗鞋机")
        if (detail.text("isBluetooth", "0") == "1") throw ClientError("此设备需要蓝牙启动，当前版本暂不支持")
        if (detail.text("payment") == "after") throw ClientError("此设备使用先用后付，当前版本暂不支持")
        val imei = detail.text("imei").ifBlank { throw ClientError("设备详情缺少标识，请先在原应用核对设备") }
        val skuResponse = post("goods/normal/skus", mapOf("goodsId" to id))
        val modes = parseModes(skuResponse)
        if (modes.isEmpty()) throw ClientError("当前设备没有可用的洗衣模式，请确认设备类型")
        return Device(id, detail.text("name", "洗衣机"), imei,
            category, detail.text("shopId"), detail.text("orgId"),
            detail.text("remainTime", "0").toIntOrNull() ?: 0, modes, detail.text("deviceErrorMsg"))
    }
    private suspend fun dryerDevice(scan: JsonObject, detail: JsonObject): Device {
        val id = detail.text("goodsId", scan.text("id")).ifBlank { throw ClientError("设备详情缺少编号") }
        if (detail.text("categoryCode", scan.text("categoryCode")) != "02") throw ClientError("请扫描烘干机二维码")
        if (detail.text("isBluetooth", "0") == "1") throw ClientError("此设备需要蓝牙启动，当前版本暂不支持")
        if (detail.text("payment") == "after") throw ClientError("此设备使用先用后付，当前版本暂不支持")
        val imei = detail.text("imei").ifBlank { throw ClientError("设备详情缺少标识，请先在原应用核对设备") }
        val skuResponse = post("goods/normal/skus", mapOf("goodsId" to id))
        val modes = parseDryerModes(skuResponse)
        if (modes.isEmpty()) throw ClientError("当前烘干机没有可用模式或时长，请在原应用核对")
        return Device(id, detail.text("name", "烘干机"), imei, "02", detail.text("shopId"), detail.text("orgId"),
            detail.text("remainTime", "0").toIntOrNull() ?: 0, modes, detail.text("deviceErrorMsg"))
    }
    fun parseModes(response: JsonElement): List<WashMode> {
        // Variants must be explicitly recognized. Unknown schemas fail closed.
        val data = if (response.isJsonObject && response.asJsonObject.has("code")) response.asJsonObject.get("data") else response
        val array = when {
            data == null || data.isJsonNull -> null
            data.isJsonArray -> data.asJsonArray
            data.isJsonObject -> listOf("skus", "skuList", "list").firstNotNullOfOrNull { key ->
                data.asJsonObject.get(key)?.takeIf { it.isJsonArray }?.asJsonArray
            }
            else -> null
        } ?: throw ClientError("洗衣模式数据格式尚未适配，请保留二维码供后续验证")
        return array.mapNotNull { element ->
            if (!element.isJsonObject) return@mapNotNull null
            val item = element.asJsonObject
            if (item.text("scanAvailable", "true") == "false") return@mapNotNull null
            val id = item.text("skuId")
            if (id.isBlank()) null else WashMode(id, item.text("name", "洗衣模式"), money(item.text("price")), item.text("feature"))
        }
    }
    fun parseDryerModes(response: JsonElement): List<WashMode> {
        val data = if (response.isJsonObject && response.asJsonObject.has("code")) response.asJsonObject.get("data") else response
        val array = when {
            data == null || data.isJsonNull -> null
            data.isJsonArray -> data.asJsonArray
            data.isJsonObject -> listOf("skus", "skuList", "list").firstNotNullOfOrNull { key ->
                data.asJsonObject.get(key)?.takeIf { it.isJsonArray }?.asJsonArray
            }
            else -> null
        } ?: throw ClientError("烘干模式数据格式尚未适配，请保留二维码供后续验证")
        return array.mapNotNull { element ->
            if (!element.isJsonObject) return@mapNotNull null
            val item = element.asJsonObject
            if (item.text("scanAvailable", "true") == "false") return@mapNotNull null
            val id = item.text("skuId").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val attr = jsonObjectValue(item.get("extAttr"))
                ?: throw ClientError("烘干时长数据格式尚未适配")
            val rawPrices = attr.get("perPrice")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: throw ClientError("烘干时长数据格式尚未适配")
            val durations = rawPrices.mapNotNull { priceElement ->
                if (!priceElement.isJsonObject) throw ClientError("烘干时长选项格式尚未适配")
                val price = priceElement.asJsonObject
                val status = price.get("status")?.let(::jsonBoolean) ?: false
                if (!status) return@mapNotNull null
                val minutes = price.text("time").toIntOrNull()?.takeIf { it in 1..1440 }
                    ?: throw ClientError("烘干时长格式异常，请在原应用核对")
                val amount = money(price.text("price").ifBlank { "0" })
                DryerDuration(minutes, amount, price.text("desc"),
                    price.get("selected")?.let(::jsonBoolean) ?: false)
            }.sortedByDescending { it.minutes }
            if (durations.isEmpty()) return@mapNotNull null
            val selected = durations.firstOrNull { it.selectedByPlatform } ?: durations.first()
            WashMode(id, item.text("name", "烘干模式"), selected.price, item.text("feature"), durations)
        }
    }
    private fun jsonObjectValue(value: JsonElement?): JsonObject? = when {
        value == null || value.isJsonNull -> null
        value.isJsonObject -> value.asJsonObject
        value.isJsonPrimitive && value.asJsonPrimitive.isString -> runCatching {
            JsonParser.parseString(value.asString).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull()
        else -> null
    }
    private fun jsonBoolean(value: JsonElement): Boolean = when {
        value.isJsonPrimitive && value.asJsonPrimitive.isBoolean -> value.asBoolean
        value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString in setOf("true", "false") -> value.asString.toBoolean()
        else -> throw ClientError("烘干可用状态格式尚未适配")
    }
    /** Existing read-only availability check; a false value does not identify offline vs occupied. */
    suspend fun machineModeAvailable(mode: WashMode): Boolean {
        val available = post("appoint/checkMachineCanUse", mapOf("skuId" to mode.id))
        if (!available.isJsonPrimitive || !available.asJsonPrimitive.isBoolean) throw ClientError("设备可用状态格式尚未适配")
        return available.asBoolean
    }
    override suspend fun quote(device: Device, mode: WashMode): Quote = quotePurchase(device, mode, null)
    override suspend fun quoteDryer(device: Device, mode: WashMode, duration: DryerDuration): Quote =
        quotePurchase(device, mode, duration)
    private suspend fun quotePurchase(device: Device, mode: WashMode, dryerDuration: DryerDuration?): Quote {
        if (device.isDryer && dryerDuration == null) throw ClientError("请重新选择可用烘干时长")
        if (!device.isDryer && dryerDuration != null) throw ClientError("洗衣设备不支持烘干时长")
        val currentDevice: Device
        val currentMode: WashMode
        val currentDuration: DryerDuration?
        if (device.isDryer) {
            val modes = parseDryerModes(post("goods/normal/skus", mapOf("goodsId" to device.id)))
            currentMode = modes.firstOrNull { it.id == mode.id }
                ?: throw ClientError("烘干模式已下架，请重新识别设备")
            currentDuration = currentMode.dryerDurations.firstOrNull { it.minutes == dryerDuration!!.minutes }
                ?: throw ClientError("所选烘干时长已不可用，请重新选择")
            currentDevice = device.copy(modes = modes)
        } else {
            currentDevice = device
            currentMode = mode.takeIf { it in device.modes }
                ?: throw ClientError("所选模式已变化，请重新识别设备")
            currentDuration = null
        }
        if (!machineModeAvailable(currentMode)) throw ClientError("此设备模式暂不可用，请刷新设备后重试")
        // APK 1.144.0 sends numeric string flags: "0" disables automatic promotion selection.
        val fields = mutableMapOf("items" to PurchaseRules.items(currentDevice, currentMode, currentDuration),
            "promotions" to "[]", "isAutoSelectPromotion" to "0")
        if (currentDevice.orgId.isNotBlank()) {
            fields["forbiddenPromotions"] = PurchaseRules.goldExclusion(currentDevice.orgId)
        }
        val data = post("trade/preview/v4", fields).asJsonObject
        return checkPointsPayment { PurchaseRules.verifyQuote(data, currentDevice, currentMode, currentDuration) }
    }
    suspend fun channels(quote: Quote): List<PayRoute> {
        val device = quote.device
        // APK 1.144.0: OrderPayPreviewAct -> PayModeFragment passes orgId, despite the wire name shopId.
        val channelShopId = device.orgId
        if (channelShopId.toLongOrNull() == null)
            throw ClientError("设备机构编号无效，请重新扫码识别设备")
        val result = post("payChannelRoute/prePay", mapOf("imei" to device.imei, "goodsId" to device.id,
            "hitAd" to "0", "payPrice" to quote.amount, "useTicket" to "0", "shopId" to channelShopId,
            "combineOrderStatus" to "false", "confirmSelectedStatus" to "false"))
        if (!result.isJsonArray) throw ClientError("支付渠道响应格式尚未适配")
        val supported = result.asJsonArray.mapNotNull {
            if (!it.isJsonObject) return@mapNotNull null
            val channel = it.asJsonObject
            if (channel.text("autoPayState", "0") == "1") return@mapNotNull null
            val method = PayMethod.entries.firstOrNull { method -> method.wire == channel.text("method") } ?: return@mapNotNull null
            PayRoute(method, channel.text("thirdChannel"), channel.text("outVoucherId"))
        }.groupBy { it.method }.values.map { routes ->
            routes.firstOrNull { it.thirdChannel.isBlank() && it.outVoucherId.isBlank() } ?: routes.first()
        }
        if (supported.isEmpty()) throw ClientError("此设备暂未提供可用的单次支付渠道")
        return supported
    }
    override suspend fun create(quote: Quote, fix: LocationFix): CreatedOrder {
        val data = post("trade/create", mapOf("items" to quote.itemsJson,
            "promotions" to PurchaseRules.goldExclusion(quote.device.orgId)), quote.device to fix).asJsonObject
        val id = data.text("orderId"); val no = data.text("tradeNo")
        val issue = try { checkPointsPayment { NoPointsPayment.verifyResponse(data) }; null }
            catch (error: ClientError) { error }
        if (id.isBlank() && no.isBlank()) throw issue ?: ClientError("订单返回内容不完整，请核对订单后再继续")
        return CreatedOrder(id, no, issue ?: if (id.isBlank() || no.isBlank())
            ClientError("订单返回内容不完整，请核对订单后再继续") else null)
    }
    suspend fun prepay(order: LocalOrder): String {
        verifyPaymentWithoutPoints(order)
        val fields = mutableMapOf("orderNo" to order.orderNo, "payType" to order.payMethod.wire, "againFlag" to if (order.phase == OrderPhase.PAYMENT_PENDING) "1" else "0")
        order.thirdChannel?.takeIf { it.isNotBlank() }?.let { fields["thirdChannel"] = it }
        order.outVoucherId?.takeIf { it.isNotBlank() }?.let { fields["outVoucherId"] = it }
        val data = post("pay/unify/prePay", fields).asJsonObject
        checkPointsPayment { NoPointsPayment.verifyResponse(data) }
        return data.text("prepayParam").ifBlank { throw ClientError("未取得支付参数，请查询订单状态") }
    }
    suspend fun balancePay(order: LocalOrder, beforeSubmit: () -> Unit = {}) {
        verifyPaymentWithoutPoints(order)
        beforeSubmit()
        try {
            val result = post("pay/unify/pay", mapOf("orderNo" to order.orderNo, "payType" to "2"))
            if (result.isJsonObject) checkPointsPayment { NoPointsPayment.verifyResponse(result.asJsonObject) }
        } catch (error: CancellationException) { throw error
        } catch (error: BusinessRejected) { throw error
        } catch (error: SessionExpired) { throw error
        } catch (_: Exception) { throw PaymentSubmittedUnconfirmed() }
    }
    private suspend fun verifyPaymentWithoutPoints(order: LocalOrder) {
        val fields = when {
            order.orderId.isNotBlank() -> mapOf("orderId" to order.orderId)
            order.orderNo.isNotBlank() -> mapOf("orderNo" to order.orderNo)
            else -> throw ClientError("订单编号不完整，请先在原应用核对")
        }
        val detail = post("order/detail", fields)
        checkPointsPayment(reportSuccess = true) {
            if (!detail.isJsonObject) throw PointsPaymentUnconfirmed()
            NoPointsPayment.verifyBill(detail.asJsonObject, order)
        }
    }
    private inline fun <T> checkPointsPayment(reportSuccess: Boolean = false, check: () -> T): T {
        val started = System.nanoTime()
        var status = DiagnosticStatus.INVALID_RESPONSE
        try {
            val result = check()
            status = DiagnosticStatus.SUCCESS
            return result
        } catch (error: PointsDeductionDetected) {
            status = DiagnosticStatus.REJECTED
            throw error
        } finally {
            if (reportSuccess || status != DiagnosticStatus.SUCCESS) DiagnosticsLog.record(
                DiagnosticOperation.PAYMENT_CHECK, status,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        }
    }
    suspend fun paid(order: LocalOrder): Boolean {
        val data = post("order/pay_status", mapOf("orderNo" to order.orderNo, "payType" to order.payMethod.wire))
        if (!data.isJsonPrimitive || !data.asJsonPrimitive.isBoolean) throw ClientError("支付状态格式尚未适配")
        return data.asBoolean
    }
    /**
     * One `order/detail` query supplies both the existing order/payment status and the
     * optional laundry run snapshot. Legacy [orderStatus] delegates here, so callers keep
     * their old contract without adding a second request.
     */
    suspend fun orderDetails(order: LocalOrder): RemoteOrderDetails {
        val fields = when {
            order.orderId.isNotBlank() -> mapOf("orderId" to order.orderId)
            order.orderNo.isNotBlank() -> mapOf("orderNo" to order.orderNo)
            else -> throw ClientError("订单编号不完整，请先在原应用核对")
        }
        val response = post("order/detail", fields)
        if (!response.isJsonObject) throw ClientError("订单详情格式尚未适配，请先在原应用核对")
        val data = response.asJsonObject
        val matches = if (order.orderId.isNotBlank()) data.text("id") == order.orderId
            else data.text("orderNo") == order.orderNo
        if (!matches) throw ClientError("订单详情编号不一致，请先在原应用核对")
        if (order.orderNo.isNotBlank() && data.text("orderNo").isNotBlank() && data.text("orderNo") != order.orderNo)
            throw ClientError("订单详情编号不一致，请先在原应用核对")
        val previousDevice = order.laundryProgress?.deviceId
        if (previousDevice != null && data.text("machineId").isNotBlank() && data.text("machineId") != previousDevice)
            throw ClientError("订单设备信息变化，请先在原应用核对")
        val code = data.text("orderStatus").toIntOrNull()
        val status = RemoteOrderStatus.entries.firstOrNull { it.wire == code }
            ?: throw ClientError("订单状态格式尚未适配，请先在原应用核对")
        return RemoteOrderDetails(status, LaundryProgressProtocol.parse(data, order, status, now()))
    }

    suspend fun orderStatus(order: LocalOrder): RemoteOrderStatus = orderDetails(order).status
    suspend fun sync(order: LocalOrder) { post("order/sync", mapOf("orderNo" to order.orderNo, "payType" to order.payMethod.wire)) }
    suspend fun cancel(order: LocalOrder) {
        val result = post("order/cancel", mapOf("orderId" to order.orderId))
        // The supplied APK declares ApiResponse<String>; code=0 plus string data is acknowledgement.
        if (!result.isJsonPrimitive || !result.asJsonPrimitive.isString) throw ClientError("取消结果尚未确认，请刷新订单")
    }

    suspend fun waterPaymentRoutes(device: WaterDevice): List<WaterPayRoute> {
        // AfterPayUseAct passes orgId as shopId here, just as the pre-pay cashier does.
        val data = post("payChannelRoute/afterPay", mapOf("imei" to device.imei, "useTicket" to "0",
            "shopId" to device.orgId, "goodsCategory" to "04"))
        return WaterRules.paymentRoutes(data)
    }

    override suspend fun refreshWaterDevice(device: WaterDevice): WaterDevice {
        val detail = post("goods/normal/details", mapOf("goodsId" to device.id))
        if (!detail.isJsonObject) throw ClientError("饮水机详情格式尚未适配")
        return WaterRules.device(detail.asJsonObject, post("goods/normal/skus", mapOf("goodsId" to device.id)))
    }

    override suspend fun waterStatus(outlet: WaterOutlet): WaterStatus =
        decodeWaterStatus(post("goods/water/sync", mapOf("skuId" to outlet.id)))

    /** Original wire-15 use/return checks popup/shop. pinpoint only generates an opening URL. */
    suspend fun waterAlipayRequirement(device: WaterDevice): WaterAlipayRequirement {
        val account = token()
        val current = if (device.tradeMain != null) device else refreshWaterDevice(device)
        if (current.id != device.id || current.imei != device.imei || current.orgId != device.orgId || current.shopId != device.shopId)
            throw ClientError("饮水机信息已变化，请重新扫码确认")
        val tradeMain = current.tradeMain?.takeIf { it >= 0 }
            ?: throw ClientError("设备未提供商户签约信息，请重新扫码或在胖乖核对")
        if (current.shopId.isBlank() || current.id.isBlank()) throw ClientError("设备信息不完整，请重新扫码确认")
        if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
        val data = post("popup/shop", mapOf("shopId" to current.shopId, "goodsId" to current.id,
            "tradeMain" to tradeMain.toString(), "multipleSwitch" to "2"))
        if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
        val popups = when {
            data.isJsonNull -> emptyList()
            data.isJsonArray -> data.asJsonArray.toList()
            else -> throw ClientError("本设备免密授权要求尚未确认，请刷新后重试")
        }
        var forcedByDevice = false
        val signingMerchants = popups.mapNotNull { row ->
            if (!row.isJsonObject) throw ClientError("本设备免密授权要求格式尚未适配")
            val item = row.asJsonObject
            val type = item.text("popupType").toIntOrNull()
                ?: throw ClientError("本设备免密授权要求格式尚未适配")
            // Types 1/4 are prompts, not signed/unsigned proof. Only type 1 + isForceUse=1
            // is shown as mandatory by the original client. Optional prompts may remain after signing.
            if (type !in setOf(1, 4)) null else {
                val force = item.get("isForceUse")
                val forceValue = if (force == null || force.isJsonNull) 0 else item.text("isForceUse").toIntOrNull()
                    ?: throw ClientError("平台返回的设备授权要求尚未确认")
                if (type == 1 && forceValue == 1) forcedByDevice = true
                val merchant = item.get("tradeMain")
                if (merchant == null || merchant.isJsonNull) tradeMain else
                    item.text("tradeMain").toIntOrNull()?.takeIf { it >= 0 }
                        ?: throw ClientError("平台返回的商户签约信息尚未确认")
            }
        }.distinct()
        if (signingMerchants.size > 1) throw ClientError("平台返回多个商户签约要求，请在胖乖核对后重试")
        // isSign is the original account Boolean query, with no invented merchant parameter.
        // Account signing does not override a device's explicit mandatory opening requirement.
        val needsSigning = if (forcedByDevice) true else {
            val signed = post("alipay/isSign", emptyMap())
            if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
            if (!signed.isJsonPrimitive || !signed.asJsonPrimitive.isBoolean)
                throw ClientError("支付宝免密签约状态尚未确认，请刷新后重试")
            !signed.asBoolean
        }
        return WaterAlipayRequirement(signingMerchants.firstOrNull() ?: tradeMain, needsSigning, forcedByDevice)
    }

    /** Called only after an explicit water confirmation, and only if the shop requires signing. */
    suspend fun waterAlipayAuthorization(device: WaterDevice, returnedTradeMain: Int? = null): WaterAlipayAuthorization? {
        val account = token()
        val requirement = waterAlipayRequirement(device)
        if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
        if (!requirement.needsSigning || (returnedTradeMain == requirement.tradeMain && !requirement.forcedByDevice)) return null
        val data = post("alipay/signUrl/pinpoint", mapOf("tradeMain" to requirement.tradeMain.toString()))
        if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
        if (!data.isJsonObject) throw ClientError("支付宝免密签约状态尚未确认，请刷新后重试")
        val link = data.asJsonObject.get("url")
        if (link == null || !link.isJsonPrimitive || !link.asJsonPrimitive.isString)
            throw ClientError("支付宝免密签约状态尚未确认，请刷新后重试")
        val url = link.asString
        // A link is an opening entry, never signed/unsigned proof. An absent entry cannot clear a shop requirement.
        if (url.isEmpty()) throw ClientError("平台仍要求免密授权，但暂未提供签约入口，请稍后刷新重试")
        parseWaterAlipaySigningTarget(url)
        return WaterAlipayAuthorization(requirement.tradeMain, url)
    }

    override suspend fun startWater(device: WaterDevice, outlet: WaterOutlet, fix: LocationFix, payment: WaterPayRoute): WaterStart =
        startWaterChecked(device, outlet, fix, payment, null)

    override suspend fun startWaterAfterAuthorization(device: WaterDevice, outlet: WaterOutlet, fix: LocationFix,
        payment: WaterPayRoute, returnedTradeMain: Int): WaterStart = startWaterChecked(device, outlet, fix, payment, returnedTradeMain)

    private suspend fun startWaterChecked(device: WaterDevice, outlet: WaterOutlet, fix: LocationFix,
        payment: WaterPayRoute, returnedTradeMain: Int?): WaterStart {
        val account = token()
        try {
            if (waterPaymentRoutes(device).none { it.wire == payment.wire && it.method == payment.method })
                throw ClientError("饮水支付渠道已变化，请刷新后重新选择")
            if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
            if (payment.requiresAlipayAgreement) {
                waterAlipayAuthorization(device, returnedTradeMain)?.let { authorization ->
                    throw WaterStartNotSent("请先在支付宝完成先享后付（免密）签约", authorization)
                }
            }
            if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
            val selected = post("payChannelRoute/addUserAfterPayChannel", mapOf("method" to payment.wire))
            // The original observer ignores this nullable String-compatible acknowledgement.
            // code=0 is channel-selection acknowledgement, not proof of an Alipay agreement.
            if (!selected.isJsonNull && !selected.isJsonPrimitive)
                throw ClientError("饮水支付方式确认响应格式尚未适配，请刷新后重试")
            if (token() != account) throw ClientError("登录账户已变化，请重新确认用水")
        } catch (error: CancellationException) { throw error
        } catch (error: SessionExpired) { throw error
        } catch (error: BusinessRejected) { throw error
        } catch (error: WaterStartNotSent) { throw error
        } catch (error: ClientError) {
            // Only queries/channel selection have run; no activation command has been sent.
            throw WaterStartNotSent(error.message ?: "饮水支付方式尚未确认")
        }
        val riskDevice = Device(device.id, device.name, device.imei, "04", device.shopId, device.orgId, 0, emptyList())
        val result = post("goods/water/unlock", mapOf("skuId" to outlet.id, "promotions" to WaterRules.promotions()),
            riskDevice to fix)
        if (!result.isJsonObject) invalidWaterResult(WATER_START_RESULT, "饮水启动结果尚未确认，请刷新状态", result.waterDataShape())
        val value = result.asJsonObject
        val msgId = value.text("msgId")
        val orderNo = value.text("orderNo")
        val pointsVerified = try { checkPointsPayment { NoPointsPayment.verifyResponse(value) }; true }
            catch (_: ClientError) { false }
        val issue = if (!pointsVerified || msgId.isBlank()) WaterCommandSubmittedUnconfirmed() else null
        DiagnosticsLog.record(WATER_START_RESULT, if (issue == null) DiagnosticStatus.SUCCESS else DiagnosticStatus.UNCONFIRMED,
            details = buildSet {
                if (orderNo.isNotBlank()) add(HAS_ORDER_NUMBER)
                add(if (msgId.isBlank()) MISSING_COMMAND_ID else HAS_COMMAND_ID)
                if (!pointsVerified) add(POINTS_UNVERIFIED)
            })
        return WaterStart(orderNo, msgId, issue)
    }

    suspend fun waterCommandAccepted(msgId: String): Boolean {
        val result = post("machine/msg/sync", mapOf("msgId" to msgId))
        if (!result.isJsonObject) {
            DiagnosticsLog.record(WATER_COMMAND_RESULT, DiagnosticStatus.INVALID_RESPONSE, details = setOf(result.waterDataShape()))
            return false
        }
        val state = result.asJsonObject.text("state")
        val accepted = state.equals("OK", true)
        val detail = when {
            accepted -> ACKNOWLEDGED
            state.isBlank() -> MISSING_COMMAND_STATE
            else -> NOT_ACKNOWLEDGED
        }
        val status = when (detail) {
            ACKNOWLEDGED -> DiagnosticStatus.SUCCESS
            MISSING_COMMAND_STATE -> DiagnosticStatus.INVALID_RESPONSE
            else -> DiagnosticStatus.UNCONFIRMED
        }
        DiagnosticsLog.record(WATER_COMMAND_RESULT, status, details = setOf(detail))
        return accepted
    }

    override suspend fun endWater(device: WaterDevice) {
        val result = post("goods/endWater", mapOf("goodsId" to device.id))
        if (!result.isJsonPrimitive || !result.asJsonPrimitive.isBoolean)
            invalidWaterResult(WATER_STOP_RESULT, "结束用水结果尚未确认，请检查设备并刷新状态", result.waterDataShape())
        if (!result.asBoolean) {
            DiagnosticsLog.record(WATER_STOP_RESULT, DiagnosticStatus.UNCONFIRMED, details = setOf(NOT_ACKNOWLEDGED))
            throw ClientError("结束用水结果尚未确认，请检查设备并刷新状态")
        }
        DiagnosticsLog.record(WATER_STOP_RESULT, DiagnosticStatus.SUCCESS, details = setOf(ACKNOWLEDGED))
    }

    suspend fun waterSettlement(session: WaterSession): LocalOrder? {
        if (session.identify.isBlank()) {
            DiagnosticsLog.record(WATER_SETTLEMENT_RESULT, DiagnosticStatus.SKIPPED, details = setOf(MISSING_IDENTIFY))
            throw ClientError("饮水结算编号尚未确认，请稍后刷新")
        }
        val response = post("order/afterPay/creating", mapOf("orderNo" to session.identify))
        if (!response.isJsonNull && !response.isJsonObject)
            invalidWaterResult(WATER_SETTLEMENT_RESULT, "饮水结算数据格式尚未适配", response.waterDataShape())
        val id = if (response.isJsonNull) "" else response.asJsonObject.text("orderId")
        if (id.isBlank()) {
            DiagnosticsLog.record(WATER_SETTLEMENT_RESULT, DiagnosticStatus.PENDING, details = setOf(BILL_PENDING, response.waterDataShape()))
            return null
        }
        val detail = post("order/detail", mapOf("orderId" to id))
        if (!detail.isJsonObject) invalidWaterResult(WATER_SETTLEMENT_RESULT, "饮水账单详情尚未确认", INVALID_BILL, detail.waterDataShape())
        val data = detail.asJsonObject
        if (data.text("id") != id || data.text("orderNo").isBlank())
            invalidWaterResult(WATER_SETTLEMENT_RESULT, "饮水账单编号不一致", BILL_ID_MISMATCH)
        val method = when (data.text("payType")) {
            "2" -> PayMethod.BALANCE
            "13", "15", "103" -> PayMethod.ALIPAY
            else -> invalidWaterResult(WATER_SETTLEMENT_RESULT, "饮水账单支付方式尚未适配，请在原应用核对", BILL_PAYMENT_UNSUPPORTED)
        }
        val expected = session.payment?.method ?: if (!session.recovered) PayMethod.BALANCE else null
        if (expected != null && method != expected)
            invalidWaterResult(WATER_SETTLEMENT_RESULT, "饮水账单支付方式发生变化，请先在原应用核对", BILL_PAYMENT_MISMATCH)
        val status = data.text("orderStatus").toIntOrNull()?.let { code -> RemoteOrderStatus.entries.firstOrNull { it.wire == code } }
            ?: invalidWaterResult(WATER_SETTLEMENT_RESULT, "饮水账单状态尚未适配", INVALID_BILL_STATUS)
        val amount = try { money(data.text("payPrice")) } catch (error: ClientError) {
            DiagnosticsLog.record(WATER_SETTLEMENT_RESULT, DiagnosticStatus.INVALID_RESPONSE, details = setOf(INVALID_AMOUNT))
            throw error
        }
        val order = LocalOrder(session.owner, session.device.name, session.outlet.name, amount,
            method, OrderPhase.CREATED, createdAt = session.startedAt, orderId = id,
            orderNo = data.text("orderNo"), syncRequested = true, category = "04")
        return OrderStates.apply(order, status).also {
            DiagnosticsLog.record(WATER_SETTLEMENT_RESULT, DiagnosticStatus.SUCCESS, details = setOf(BILL_READY))
        }
    }

    suspend fun waterBillPaymentRoute(order: LocalOrder): LocalOrder {
        if (!order.isWater || order.payMethod != PayMethod.ALIPAY) return order
        // The original cashier resolves a bill's available *single-payment* route separately.
        // In particular, a start channel of 15 must not be sent to the Alipay payV2 SDK as if it were 13.
        val data = post("payChannelRoute/againPay", mapOf("orderNo" to order.orderNo, "confirmSelectedStatus" to "false"))
        if (!data.isJsonArray) throw ClientError("饮水账单支付渠道格式尚未适配")
        val route = data.asJsonArray.firstOrNull { item -> item.isJsonObject && item.asJsonObject.let {
            it.text("method") == PayMethod.ALIPAY.wire && it.text("isThird", "0") in setOf("0", "false") &&
                it.text("thirdChannel").isBlank() && it.text("outVoucherId").isBlank() &&
                it.text("autoPayState", "0") in setOf("0", "false") && it.text("canChecked", "true") !in setOf("0", "false")
        } }
        if (route == null) throw ClientError("这笔饮水账单暂未提供支付宝单次支付渠道，请在原应用完成支付后刷新")
        return order.copy(thirdChannel = "", outVoucherId = "")
    }
}
