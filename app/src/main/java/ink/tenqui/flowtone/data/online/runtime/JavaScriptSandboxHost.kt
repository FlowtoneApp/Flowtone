package ink.tenqui.flowtone.data.online.runtime

import android.content.Context
import android.util.Log
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Flowtone 进程只持有一个 sandbox；每个已安装扩展由它创建独立 isolate。 */
class JavaScriptSandboxHost(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    @Volatile private var sandbox: JavaScriptSandbox? = null
    @Volatile private var cachedScriptLoginSupported: Boolean? = null

    fun isRuntimeSupported(): Boolean =
        runCatching { JavaScriptSandbox.isSupported() }.getOrDefault(false)

    /**
     * 供登录目录同步读取当前设备对一次性脚本登录沙盒的支持状态：
     * - 若已完成连接级 feature 核验（`JS_FEATURE_MESSAGE_PORTS` 与 `JS_FEATURE_PROMISE_RETURN`），返回真实核验结果；
     * - 未连接前退回 `JavaScriptSandbox.isSupported()` 基础探测。
     */
    fun isScriptLoginRuntimeSupported(): Boolean =
        cachedScriptLoginSupported ?: isRuntimeSupported()

    /**
     * 在安装或重载含 `script` 登录方法的扩展时预先连接并核验底层沙盒必需的 feature，
     * 确保纯登录扩展（`capabilities: []`）也能准确反映真实 feature 可用性。
     */
    suspend fun ensureScriptLoginSupportVerified(): Boolean {
        if (!isRuntimeSupported()) {
            cachedScriptLoginSupported = false
            return false
        }
        return mutex.withLock {
            runCatching {
                val shared = getOrConnectSandboxLocked()
                val supported = hasRequiredScriptFeatures(shared)
                cachedScriptLoginSupported = supported
                supported
            }.getOrElse {
                cachedScriptLoginSupported = false
                false
            }
        }
    }

    suspend fun createIsolate(
        maxHeapBytes: Long = MaxHeapBytes,
        maxReturnBytes: Int = MaxReturnBytes
    ): JavaScriptIsolate? {
        require(maxHeapBytes > 0L && maxReturnBytes > 0) { "Isolate 资源上限必须为正数" }
        if (!isRuntimeSupported()) {
            cachedScriptLoginSupported = false
            return null
        }
        return mutex.withLock {
            val shared = getOrConnectSandboxLocked()
            if (!hasRequiredScriptFeatures(shared)) {
                cachedScriptLoginSupported = false
                return@withLock null
            }
            cachedScriptLoginSupported = true
            val parameters = buildStartupParameters(shared, maxHeapBytes, maxReturnBytes)
            try {
                shared.createIsolate(parameters)
            } catch (_: IllegalStateException) {
                // 若共享沙盒服务进程曾因极端底层异常终止，清理失效句柄并重新连接一次。
                runCatching { shared.close() }
                sandbox = null
                val reconnected = getOrConnectSandboxLocked()
                if (!hasRequiredScriptFeatures(reconnected)) {
                    cachedScriptLoginSupported = false
                    null
                } else {
                    cachedScriptLoginSupported = true
                    reconnected.createIsolate(buildStartupParameters(reconnected, maxHeapBytes, maxReturnBytes))
                }
            }
        }
    }

    private fun hasRequiredScriptFeatures(targetSandbox: JavaScriptSandbox): Boolean =
        targetSandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_MESSAGE_PORTS) &&
            targetSandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_PROMISE_RETURN)

    private suspend fun getOrConnectSandboxLocked(): JavaScriptSandbox =
        sandbox ?: withContext(Dispatchers.IO) {
            JavaScriptSandbox.createConnectedInstanceAsync(appContext).get(10, TimeUnit.SECONDS)
        }.also { sandbox = it }

    private fun buildStartupParameters(
        targetSandbox: JavaScriptSandbox,
        maxHeapBytes: Long,
        maxReturnBytes: Int
    ): IsolateStartupParameters = IsolateStartupParameters().apply {
        setMaxEvaluationReturnSizeBytes(maxReturnBytes)
        if (targetSandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) {
            setMaxHeapSizeBytes(maxHeapBytes)
        }
    }

    fun supportsConsole(): Boolean =
        sandbox?.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_CONSOLE_MESSAGING) == true

    override fun close() {
        runCatching { sandbox?.close() }.onFailure { Log.w(LogTag, "sandbox close failed", it) }
        sandbox = null
    }

    companion object {
        private const val LogTag = "FlowtoneExtension"
        const val MaxHeapBytes = 24L * 1024 * 1024
        const val MaxReturnBytes = 2 * 1024 * 1024
        const val LoginIsolateMaxHeapBytes = 12L * 1024 * 1024
        const val LoginIsolateMaxReturnBytes = 256 * 1024
    }
}
