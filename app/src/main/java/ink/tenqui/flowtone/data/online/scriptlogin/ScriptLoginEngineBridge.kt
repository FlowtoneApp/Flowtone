package ink.tenqui.flowtone.data.online.scriptlogin

import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.Message
import androidx.javascriptengine.MessagePort
import androidx.javascriptengine.MessagePortClient
import ink.tenqui.flowtone.data.online.runtime.JavaScriptSandboxHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 一次性 Login Isolate 的底层 JS 沙盒执行通道抽象：
 * - 真实 Android 环境由 [AndroidXLoginJsEngineFactory] 通过 [JavaScriptSandboxHost] 创建独立 [JavaScriptIsolate]；
 * - 不注册任何 console 输出通道，不共享常驻 Provider Isolate 的实例、端口、全局状态或执行器；
 * - 单次脚本执行超时或主动关闭时立即 `close()` 对应 Isolate，释放 V8 资源。
 */
internal interface LoginJsEngineBridge : AutoCloseable {
    fun bindMessagePort(portName: String, onMessageFromJs: (String) -> Unit)
    fun postMessageToJs(message: String)
    suspend fun evaluateJavaScript(script: String, timeoutMillis: Long): String
}

internal fun interface LoginJsEngineFactory {
    suspend fun createBridge(): LoginJsEngineBridge?
}

internal class AndroidXLoginJsEngineFactory(
    private val sandboxHost: JavaScriptSandboxHost
) : LoginJsEngineFactory {
    override suspend fun createBridge(): LoginJsEngineBridge? {
        val isolate = sandboxHost.createIsolate(
            maxHeapBytes = JavaScriptSandboxHost.LoginIsolateMaxHeapBytes,
            maxReturnBytes = JavaScriptSandboxHost.LoginIsolateMaxReturnBytes
        ) ?: return null
        return AndroidXLoginJsEngineBridge(isolate)
    }
}

internal class AndroidXLoginJsEngineBridge(
    private val isolate: JavaScriptIsolate
) : LoginJsEngineBridge {
    private val closed = AtomicBoolean(false)
    private val portLock = Any()
    private val callbackExecutor = Executors.newSingleThreadExecutor()
    private var port: MessagePort? = null

    override fun bindMessagePort(portName: String, onMessageFromJs: (String) -> Unit) {
        synchronized(portLock) {
            check(!closed.get() && port == null) { "Login Isolate 消息端口已关闭或重复初始化" }
            port = isolate.createMessageChannel(
                portName,
                callbackExecutor,
                MessagePortClient { message ->
                    if (!closed.get() && message.type == Message.TYPE_STRING) {
                        onMessageFromJs(message.string)
                    }
                }
            )
        }
    }

    override fun postMessageToJs(message: String) {
        if (closed.get()) return
        synchronized(portLock) {
            if (closed.get()) return
            val activePort = port ?: return
            runCatching {
                activePort.postMessage(Message.createStringMessage(message))
            }
        }
    }

    override suspend fun evaluateJavaScript(script: String, timeoutMillis: Long): String =
        withContext(Dispatchers.IO) {
            check(!closed.get()) { "Login Isolate 已关闭" }
            val future = isolate.evaluateJavaScriptAsync(script)
            try {
                future.get(timeoutMillis.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            } catch (timeout: TimeoutException) {
                // 单次执行超时（例如死循环或未决 Promise）时立即关闭该 Isolate 终止其 V8 执行。
                close()
                throw timeout
            } catch (error: Exception) {
                val cause = error.cause ?: error
                if (closed.get()) {
                    throw cause
                }
                throw cause
            }
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(portLock) {
            runCatching { port?.close() }
            port = null
        }
        runCatching { isolate.close() }
        callbackExecutor.shutdownNow()
    }
}
