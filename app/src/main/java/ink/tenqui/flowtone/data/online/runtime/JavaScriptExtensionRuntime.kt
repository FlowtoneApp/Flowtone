package ink.tenqui.flowtone.data.online.runtime

import android.util.Log
import androidx.javascriptengine.JavaScriptException
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.Message
import androidx.javascriptengine.MessagePort
import androidx.javascriptengine.MessagePortClient
import ink.tenqui.flowtone.data.online.network.AdmissionAwareExtensionNetworkClient
import ink.tenqui.flowtone.data.online.network.ExtensionHttpMethod
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.MaxExtensionRequestBytes
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkClient
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkResourceExhaustedException
import ink.tenqui.flowtone.data.online.network.GlobalExtensionNetworkLimiter
import ink.tenqui.flowtone.data.online.credential.CredentialResolutionException
import ink.tenqui.flowtone.data.online.configuration.ConfigurationValue
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.configuration.extensionRuntimeConfigurationSnapshot
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.data.online.sanitizePaginationDiagnosticText
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal interface JavaScriptJsonInvoker {
    val extensionId: String
    suspend fun invokeJson(method: String, request: JSONObject): String
    suspend fun invokeJson(method: String): String
    suspend fun invokeObject(method: String, request: JSONObject): JSONObject =
        JSONObject(invokeJson(method, request))
}

/** 一个扩展一个 isolate；能力代理仅通过它调用 JS，Host API 与生命周期在这里统一管理。 */
class JavaScriptExtensionRuntime(
    val installed: InstalledExtension,
    private val isolate: JavaScriptIsolate,
    private val network: ExtensionNetworkClient,
    private val privateCache: ExtensionPrivateCache,
    private val configStore: ExtensionConfigStore? = null
) : AutoCloseable, JavaScriptJsonInvoker {
    override val extensionId: String = installed.manifest.id
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callbackExecutor = Executors.newSingleThreadExecutor()
    private val closed = AtomicBoolean(false)
    private val portLock = Any()
    private val configRefreshMutex = Mutex()
    private val configUpdateSequence = AtomicLong()
    private val pendingConfigUpdates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private lateinit var port: MessagePort

    suspend fun start() {
        check(!closed.get()) { "扩展 runtime 已关闭" }
        port = isolate.createMessageChannel(PortName, callbackExecutor, MessagePortClient(::onMessage))
        evaluateStatements(bootstrapScript() + "\n" + installed.directory.resolve("main.js").readText())
    }

    override suspend fun invokeObject(method: String, request: JSONObject): JSONObject {
        return JSONObject(invokeJson(method, request))
    }

    override suspend fun invokeJson(method: String, request: JSONObject): String {
        require(MethodName.matches(method)) { "非法扩展方法" }
        return evaluateExpression(
            expression = "JSON.stringify(await globalThis.flowtoneExtension.$method(${request}))",
            method = method
        )
    }

    override suspend fun invokeJson(method: String): String {
        require(MethodName.matches(method)) { "非法扩展方法" }
        return evaluateExpression(
            expression = "JSON.stringify(await globalThis.flowtoneExtension.$method())",
            method = method
        )
    }

    /** 更新闭包中的配置，并等待对应的 JS 确认。 */
    internal suspend fun refreshConfiguration(): Boolean = configRefreshMutex.withLock {
        if (closed.get()) return@withLock false
        val id = "config-" + configUpdateSequence.incrementAndGet()
        val acknowledgement = CompletableDeferred<Unit>()
        val message = JSONObject()
            .put("id", id)
            .put("type", "config.update")
            .put("payload", JSONObject(configurationPayload()))
        try {
            synchronized(portLock) {
                check(!closed.get() && ::port.isInitialized) { "扩展 runtime 或消息端口不可用" }
                pendingConfigUpdates[id] = acknowledgement
                port.postMessage(Message.createStringMessage(message.toString()))
            }
            val confirmed = withTimeoutOrNull(ConfigRefreshTimeoutMillis) {
                acknowledgement.await()
                true
            } ?: false
            if (!confirmed) {
                throw TimeoutException("等待扩展配置刷新确认超时：$extensionId")
            }
            true
        } finally {
            pendingConfigUpdates.remove(id, acknowledgement)
        }
    }

    private fun onMessage(message: Message) {
        if (closed.get() || message.type != Message.TYPE_STRING) return
        val incoming = runCatching { JSONObject(message.string) }.getOrNull() ?: return
        val requestId = incoming.optString("id")
        if (requestId.isEmpty()) return
        if (incoming.optString("type") == "config.update.ack") {
            synchronized(portLock) {
                if (closed.get()) return
                val acknowledgement = pendingConfigUpdates.remove(requestId) ?: return
                if (incoming.opt("ok") == true) {
                    acknowledgement.complete(Unit)
                } else {
                    acknowledgement.completeExceptionally(
                        IllegalStateException(
                            incoming.optString("error").ifBlank { "扩展拒绝配置更新：$extensionId" }
                        )
                    )
                }
            }
            return
        }
        val admission = if (incoming.optString("type") == "http.request") {
            val client = network as? AdmissionAwareExtensionNetworkClient
            val accepted = client?.tryAcquireAdmission()
            if (client != null && accepted == null) {
                reply(failure(requestId, "RESOURCE_EXHAUSTED", "Flowtone Host 网络资源已满"))
                return
            }
            accepted
        } else null
        scope.launch {
            val reply = when (incoming.optString("type")) {
                "http.request" -> handleHttpRequest(requestId, incoming.optJSONObject("payload"), admission)
                "cache.get" -> handleCacheGet(requestId, incoming.optJSONObject("payload"))
                "cache.set" -> handleCacheSet(requestId, incoming.optJSONObject("payload"))
                "cache.remove" -> handleCacheRemove(requestId, incoming.optJSONObject("payload"))
                "cache.clear" -> cacheRequest(requestId) { privateCache.clear(extensionId); success(requestId, JSONObject.NULL) }
                "log" -> success(requestId, JSONObject.NULL)
                else -> failure(requestId, "UNKNOWN_TYPE", "未知 RPC 类型")
            }
            reply(reply)
        }
    }

    private fun reply(value: JSONObject) {
        if (!closed.get() && ::port.isInitialized) {
            runCatching { port.postMessage(Message.createStringMessage(value.toString())) }
        }
    }

    private suspend fun handleHttpRequest(id: String, payload: JSONObject?, admission: GlobalExtensionNetworkLimiter.Admission?): JSONObject {
        var delegated = false
        return try {
            val request = try { parseExtensionHttpRequest(payload) } catch (_: IllegalArgumentException) {
                return failure(id, "INVALID_REQUEST", "HTTP 请求参数非法")
            }
            val response = if (admission != null && network is AdmissionAwareExtensionNetworkClient) {
                delegated = true; network.executeAdmitted(request, admission)
            } else network.execute(request)
            success(id, JSONObject().put("status", response.statusCode).put("headers", JSONObject(response.headers.mapValues { it.value.joinToString(",") })).put("body", response.body.decodeToString()))
        } catch (error: Exception) {
            val type = extensionHttpErrorType(error)
            failure(id, type, type)
        } finally { if (!delegated) admission?.close() }
    }

    private fun handleCacheGet(id: String, payload: JSONObject?) = cacheRequest(id) {
        val key = payload?.stringOrNull("key") ?: return@cacheRequest failure(id, "INVALID_REQUEST", "cache key 必须是字符串")
        success(id, JSONObject().put("value", privateCache.get(extensionId, key) ?: JSONObject.NULL))
    }
    private fun handleCacheSet(id: String, payload: JSONObject?) = cacheRequest(id) {
        val key = payload?.stringOrNull("key") ?: return@cacheRequest failure(id, "INVALID_REQUEST", "cache key 必须是字符串")
        val value = payload.stringOrNull("value") ?: return@cacheRequest failure(id, "INVALID_REQUEST", "cache value 必须是字符串")
        privateCache.set(extensionId, key, value); success(id, JSONObject.NULL)
    }
    private fun handleCacheRemove(id: String, payload: JSONObject?) = cacheRequest(id) {
        val key = payload?.stringOrNull("key") ?: return@cacheRequest failure(id, "INVALID_REQUEST", "cache key 必须是字符串")
        privateCache.remove(extensionId, key); success(id, JSONObject.NULL)
    }
    private inline fun cacheRequest(id: String, block: () -> JSONObject): JSONObject = try { block() } catch (error: Exception) { failure(id, "CACHE_ERROR", error.javaClass.simpleName) }
    private fun JSONObject.stringOrNull(name: String): String? = opt(name) as? String

    private suspend fun evaluateStatements(script: String): String =
        evaluateWrapped("(async()=>{$script})()", method = "bootstrap")
    private suspend fun evaluateExpression(expression: String, method: String? = null): String =
        evaluateWrapped("(async()=>{return ($expression);})()", method = method)
    private suspend fun evaluateWrapped(script: String, method: String? = null): String = withContext(Dispatchers.IO) {
        try { isolate.evaluateJavaScriptAsync(script).get(EvaluationTimeoutSeconds, TimeUnit.SECONDS) }
        catch (error: Exception) {
            val cause = error.cause ?: error
            if (cause !is kotlinx.coroutines.CancellationException) {
                val methodDetail = method?.let { " method=$it" }.orEmpty()
                val safeMessage = sanitizePaginationDiagnosticText(cause.message)
                runCatching {
                    Log.w(LogTag, "extension.js.failed extension=$extensionId$methodDetail type=${cause.javaClass.simpleName} message=\"$safeMessage\"")
                }
            }
            throw cause
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(portLock) {
            pendingConfigUpdates.values.forEach {
                it.completeExceptionally(IllegalStateException("扩展 runtime 已关闭：$extensionId"))
            }
            pendingConfigUpdates.clear()
            if (::port.isInitialized) port.close()
        }
        scope.cancel(); isolate.close(); callbackExecutor.shutdownNow()
    }

    internal fun bootstrapScript(): String = """
        const __port = await android.getNamedPort('$PortName');
        const __pending = new Map(); let __sequence = 0;
        __port.onmessage = event => { let message; try { message = JSON.parse(event.data); } catch (_) { return; }
          if (message.type === 'config.update') {
            try {
              __flowtoneSetConfig(message.payload);
              __port.postMessage(JSON.stringify({id: message.id, type: 'config.update.ack', ok: true}));
            } catch (error) {
              __port.postMessage(JSON.stringify({id: message.id, type: 'config.update.ack', ok: false, error: String(error?.stack || error)}));
            }
            return;
          }
          const pending = __pending.get(message.id); if (!pending) return; __pending.delete(message.id);
          message.ok ? pending.resolve(message.result) : pending.reject(new Error(message.error?.type || 'HOST_ERROR')); };
        function __rpc(type, payload) { const id = 'req-' + (++__sequence) + '-' + Date.now(); return new Promise((resolve, reject) => { __pending.set(id, {resolve, reject}); __port.postMessage(JSON.stringify({id, type, payload})); }); }
        let __flowtoneConfigSchemaValid = false;
        let __flowtoneConfigFields = Object.freeze({});
        let __flowtoneConfigValues = Object.freeze({});
        function __flowtoneSetConfig(snapshot) {
          __flowtoneConfigSchemaValid = snapshot.schemaValid === true;
          __flowtoneConfigFields = Object.freeze(snapshot.fields || {});
          __flowtoneConfigValues = Object.freeze(snapshot.values || {});
        }
        __flowtoneSetConfig(${configurationPayload()});
        const __flowtoneConfigGet = (...args) => {
          if (args.length !== 1 || typeof args[0] !== 'string') throw new Error('INVALID_CONFIG_REQUEST');
          if (!__flowtoneConfigSchemaValid) throw new Error('CONFIG_SCHEMA_INVALID');
          const fieldType = __flowtoneConfigFields[args[0]];
          if (fieldType === undefined) throw new Error('CONFIG_FIELD_NOT_DECLARED');
          if (fieldType === 'Secret') throw new Error('SECRET_CONFIGURATION_UNAVAILABLE');
          return Object.prototype.hasOwnProperty.call(__flowtoneConfigValues, args[0])
            ? __flowtoneConfigValues[args[0]] : null;
        };
        globalThis.flowtone = Object.freeze({http:Object.freeze({request:request=>__rpc('http.request',request)}),cache:Object.freeze({get:async key=>(await __rpc('cache.get',{key})).value,set:(key,value)=>__rpc('cache.set',{key,value}),remove:key=>__rpc('cache.remove',{key}),clear:()=>__rpc('cache.clear',{})}),config:Object.freeze({get:__flowtoneConfigGet}),log:Object.freeze({debug:message=>__rpc('log',{level:'debug',message:String(message)}),info:message=>__rpc('log',{level:'info',message:String(message)}),warn:message=>__rpc('log',{level:'warn',message:String(message)}),error:message=>__rpc('log',{level:'error',message:String(message)})})});
    """.trimIndent()

    private fun configurationPayload(): String {
        val snapshot = extensionRuntimeConfigurationSnapshot(
            schema = installed.descriptor.configurationSchema,
            savedValues = configStore?.load(extensionId).orEmpty()
        )
        return JSONObject().apply {
            put("schemaValid", snapshot.schemaValid)
            put("fields", JSONObject().apply {
                snapshot.fields.forEach { (id, type) -> put(id, type.name) }
            })
            put("values", JSONObject().apply {
                snapshot.values.forEach { (id, value) ->
                    put(id, when (value) {
                        is ConfigurationValue.StringValue -> value.value
                        is ConfigurationValue.BooleanValue -> value.value
                    })
                }
            })
        }.toString()
    }

    private fun success(id: String, value: Any?) = JSONObject().put("id", id).put("ok", true).put("result", value)
    private fun failure(id: String, type: String, message: String) = JSONObject().put("id", id).put("ok", false).put("error", JSONObject().put("type", type).put("message", message))
    private companion object {
        val MethodName = Regex("[A-Za-z][A-Za-z0-9_]*")
        const val PortName = "flowtone-host"
        const val EvaluationTimeoutSeconds = 20L
        const val ConfigRefreshTimeoutMillis = 20_000L
        const val LogTag = "FlowtoneExtension"
    }
}

internal fun buildExtensionRuntimeConfigurationJson(
    installed: InstalledExtension,
    configStore: ExtensionConfigStore?
): String {
    val snapshot = extensionRuntimeConfigurationSnapshot(
        schema = installed.descriptor.configurationSchema,
        savedValues = configStore?.load(installed.manifest.id).orEmpty()
    )
    return JSONObject().apply {
        put("schemaValid", snapshot.schemaValid)
        put("fields", JSONObject().apply {
            snapshot.fields.forEach { (id, type) -> put(id, type.name) }
        })
        put("values", JSONObject().apply {
            snapshot.values.forEach { (id, value) ->
                put(
                    id,
                    when (value) {
                        is ConfigurationValue.StringValue -> value.value
                        is ConfigurationValue.BooleanValue -> value.value
                    }
                )
            }
        })
    }.toString()
}

internal fun parseExtensionHttpRequest(payload: JSONObject?): ExtensionHttpRequest {
    require(payload != null)
    val methodValue = if (payload.has("method")) payload.opt("method") as? String else "GET"
    val method = ExtensionHttpMethod.entries.firstOrNull { it.name.uppercase() == methodValue }
    require(method != null)
    val url = payload.opt("url") as? String
    require(!url.isNullOrBlank())
    val uri = runCatching { java.net.URI(url) }.getOrNull()
    require(uri != null && uri.isAbsolute && uri.host != null && uri.userInfo == null && uri.fragment == null &&
        (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)))
    val headers = if (payload.has("headers")) {
        val json = payload.opt("headers") as? JSONObject
        require(json != null)
        json.keys().asSequence().associateWith { key ->
            require(key.isNotEmpty() && key.all { it.code in 33..126 && it !in "()<>@,;:/[]?={}\\\"" })
            val value = json.opt(key) as? String
            require(value != null && value.all { it == '\t' || it.code in 32..126 })
            value
        }
    } else emptyMap()
    val body = if (payload.has("body")) {
        val bodyText = payload.opt("body") as? String
        require(bodyText != null)
        bodyText.toByteArray(Charsets.UTF_8).also { require(it.size <= MaxExtensionRequestBytes) }
    } else null
    require(method != ExtensionHttpMethod.Get || body == null)
    val credentialRequestId = if (payload.has("credential")) {
        val credential = payload.opt("credential") as? JSONObject
        require(credential != null && credential.keys().asSequence().toSet() == setOf("requestId"))
        val id = credential.opt("requestId") as? String
        require(id != null && CredentialRequestId.matches(id))
        id
    } else null
    return ExtensionHttpRequest(method, url, headers, body, credentialRequestId)
}

private val CredentialRequestId = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,63}")

internal fun extensionHttpErrorType(error: Exception): String = when (error) {
    is CredentialResolutionException -> error.code.name
    is ExtensionNetworkResourceExhaustedException -> "RESOURCE_EXHAUSTED"
    is SocketTimeoutException, is TimeoutException -> "TIMEOUT"
    else -> "NETWORK_ERROR"
}
