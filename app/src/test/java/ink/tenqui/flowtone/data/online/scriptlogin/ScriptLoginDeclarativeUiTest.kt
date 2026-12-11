package ink.tenqui.flowtone.data.online.scriptlogin

import android.os.Parcelable
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import ink.tenqui.flowtone.data.online.configuration.ExtensionConfigStore
import ink.tenqui.flowtone.data.online.credential.CredentialGrantRepository
import ink.tenqui.flowtone.data.online.credential.CredentialGrantStore
import ink.tenqui.flowtone.data.online.credential.CredentialSecretKeyProvider
import ink.tenqui.flowtone.data.online.credential.CredentialSecretReadResult
import ink.tenqui.flowtone.data.online.credential.CredentialSecretStore
import ink.tenqui.flowtone.data.online.credential.CredentialSourceRepository
import ink.tenqui.flowtone.data.online.credential.CredentialSourceStore
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodIdentity
import ink.tenqui.flowtone.data.online.credential.NamedSecretField
import ink.tenqui.flowtone.data.online.credential.NamedSecretType
import ink.tenqui.flowtone.data.online.login.BoundScriptLoginContract
import ink.tenqui.flowtone.data.online.login.LoginExecutionCoordinator
import ink.tenqui.flowtone.data.online.login.LoginExecutionState
import ink.tenqui.flowtone.data.online.login.SensitiveCharBuffer
import ink.tenqui.flowtone.data.online.login.StagedLoginIdentityVerifier
import ink.tenqui.flowtone.data.online.login.StagedLoginSecrets
import ink.tenqui.flowtone.data.online.network.ExtensionHttpRequest
import ink.tenqui.flowtone.data.online.network.ExtensionHttpResponse
import ink.tenqui.flowtone.data.online.network.ExtensionNetworkGateway
import ink.tenqui.flowtone.data.online.packageformat.ExtensionPackageInstaller
import ink.tenqui.flowtone.data.online.packageformat.InstalledExtension
import ink.tenqui.flowtone.ui.screens.ScriptFormActionPreparation
import ink.tenqui.flowtone.ui.screens.ScriptLoginFormDraftState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.Serializable
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * 阶段 6E.2 声明式登录 UI 协议、表单状态管理、敏感输入生命周期与离线/可恢复重提端到端测试。
 *
 * 环境边界说明：
 * - 本测试运行于 JVM 单元测试环境，验证 `LoginUiDocumentParser` 全量协议与拒绝规则、`ScriptLoginFormDraftState`
 *   任务+revision 状态作用域、宿主前置校验、敏感缓冲清零、非持久化类型边界，以及通过 `node:vm` 子进程运行打包后的
 *   `login-script-demo`（含完全离线演示 `script_offline_ui_demo` 与可恢复服务端错误重提）；
 * - 原生 Compose 组件树渲染、深色主题、长文本、小屏滚动与忙碌态按钮禁用由 `androidTest` 下的
 *   `CredentialScriptLoginRendererAndroidTest` 覆盖，不以 JVM 测试宣称真机 UI 验收。
 */
class ScriptLoginDeclarativeUiTest {

    // 场景 1 & 2：阶段 6E.1 旧版单按钮协议兼容 + 阶段 6E.2 全部新增组件与语义属性解析
    @Test
    fun legacy6e1CompatibilityAnd6e2FullComponentProtocolParsing() {
        // 1. 阶段 6E.1 旧版单按钮文档（省略 submitFields 与 variant）继续正常解析，隐式范围仅限旧版字段
        val legacyDoc = LoginUiDocumentParser.parse(
            JSONObject(
                """
                {
                  "revision": 1,
                  "title": "旧版登录表单",
                  "components": [
                    { "type": "text", "text": "旧版说明" },
                    { "type": "textField", "id": "user", "label": "用户名", "required": true },
                    { "type": "passwordField", "id": "pass", "label": "密码", "required": true },
                    { "type": "button", "label": "提交", "actionId": "legacy_submit" }
                  ]
                }
                """.trimIndent()
            )
        )
        assertEquals(setOf("user", "pass"), legacyDoc.allowedFieldIdsForAction("legacy_submit"))
        assertEquals(setOf("pass"), legacyDoc.sensitiveFieldIds)

        // 2. 阶段 6E.2 八类组件与受限语义枚举完整解析
        val fullDoc = LoginUiDocumentParser.parse(
            JSONObject(
                """
                {
                  "revision": 3,
                  "title": "分步安全验证",
                  "description": "宿主控制视觉样式与安全边界",
                  "components": [
                    { "type": "text", "id": "h1", "text": "安全提示标题", "variant": "heading" },
                    { "type": "text", "text": "次级辅助说明", "variant": "secondary" },
                    { "type": "error", "id": "form_err", "message": "账号需要额外验证" },
                    { "type": "textField", "id": "email", "label": "邮箱", "placeholder": "demo@example.test", "required": true, "maxLength": 96, "inputType": "email" },
                    { "type": "passwordField", "id": "password", "label": "密码", "required": true, "maxLength": 72 },
                    { "type": "codeField", "id": "otp", "label": "动态验证码", "required": true, "length": 6, "charset": "digits" },
                    { "type": "checkbox", "id": "trust_device", "label": "记住测试会话", "defaultChecked": true },
                    {
                      "type": "select",
                      "id": "channel",
                      "label": "验证方式",
                      "required": true,
                      "defaultOptionId": "email_ch",
                      "options": [
                        { "id": "email_ch", "label": "邮箱验证码" },
                        { "id": "sms_ch", "label": "短信验证码" }
                      ]
                    },
                    { "type": "error", "fieldId": "otp", "message": "上次输入的验证码已过期" },
                    {
                      "type": "button",
                      "label": "提交验证",
                      "actionId": "submit_all",
                      "variant": "primary",
                      "submitFields": ["email", "password", "otp", "trust_device", "channel"]
                    },
                    {
                      "type": "button",
                      "label": "仅重发验证码",
                      "actionId": "resend_code",
                      "variant": "secondary",
                      "submitFields": ["email", "channel"]
                    },
                    {
                      "type": "button",
                      "label": "放弃登录",
                      "actionId": "cancel_flow",
                      "variant": "text",
                      "submitFields": []
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        assertEquals(3, fullDoc.revision)
        assertEquals(setOf("email", "password", "otp", "trust_device", "channel"), fullDoc.inputFieldIds)
        // passwordField 与 codeField 均按敏感输入登记
        assertEquals(setOf("password", "otp"), fullDoc.sensitiveFieldIds)
        assertEquals(setOf("email", "channel"), fullDoc.allowedFieldIdsForAction("resend_code"))
        assertEquals(emptySet<String>(), fullDoc.allowedFieldIdsForAction("cancel_flow"))

        val heading = fullDoc.components[0] as LoginUiComponent.Text
        assertEquals(LoginUiTextVariant.Heading, heading.variant)
        val emailField = fullDoc.inputComponentFor("email") as LoginUiComponent.TextField
        assertEquals(LoginUiTextInputType.Email, emailField.inputType)
        assertEquals(96, emailField.maxLength)
        val codeField = fullDoc.inputComponentFor("otp") as LoginUiComponent.CodeField
        assertEquals(6, codeField.exactLength)
        assertEquals(6, codeField.maxLength)
        assertEquals(LoginUiCodeCharset.Digits, codeField.charset)
    }

    // 场景 3：拒绝自定义样式、敏感预填、HTML/Markdown/外部链接、多按钮省略 submitFields 及非法字段引用
    @Test
    fun rejectsCustomStylingPrefillExternalLinksImplicitSubmitFieldsAndUnknownComponents() {
        val rejectedDocuments = listOf(
            // 自定义颜色、字号、圆角、尺寸或动画
            """{"revision":1,"title":"登录","components":[{"type":"text","text":"说明","color":"#FF0000"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"button","label":"确定","actionId":"ok","submitFields":[],"cornerRadius":16}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"textField","id":"u","label":"账号","fontSize":18},{"type":"button","label":"确定","actionId":"ok","submitFields":["u"]}]}""",
            // 密码或验证码或文本框预填值
            """{"revision":1,"title":"登录","components":[{"type":"passwordField","id":"pw","label":"密码","value":"prefilled"},{"type":"button","label":"确定","actionId":"ok","submitFields":["pw"]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"passwordField","id":"pw","label":"密码","defaultValue":"prefilled"},{"type":"button","label":"确定","actionId":"ok","submitFields":["pw"]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"codeField","id":"otp","label":"验证码","value":"123456"},{"type":"button","label":"确定","actionId":"ok","submitFields":["otp"]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"textField","id":"u","label":"账号","defaultValue":"admin"},{"type":"button","label":"确定","actionId":"ok","submitFields":["u"]}]}""",
            // HTML、Markdown 超链接与外部可执行链接（text 与 error 均禁止）
            """{"revision":1,"title":"登录","components":[{"type":"error","message":"请访问 https://phishing.example.org 重置密码"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"error","message":"点击 [找回密码](https://evil.test)"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"text","text":"javascript:alert(1)"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"error","message":"<b>系统错误</b>"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            // 新协议组件（如 codeField / variant）省略 button.submitFields 必须拒绝，防止静默扩大敏感提交范围
            """{"revision":1,"title":"登录","components":[{"type":"codeField","id":"otp","label":"验证码"},{"type":"button","label":"提交","actionId":"go"}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"passwordField","id":"pw","label":"密码"},{"type":"button","label":"提交","actionId":"go","variant":"primary"}]}""",
            // 多按钮表单省略 submitFields 必须拒绝（防止次级/取消按钮隐式携带密码）
            """{"revision":1,"title":"登录","components":[{"type":"passwordField","id":"pw","label":"密码"},{"type":"button","label":"登录","actionId":"go"},{"type":"button","label":"取消","actionId":"cancel"}]}""",
            // error.fieldId 引用不存在的字段或非输入组件 ID
            """{"revision":1,"title":"登录","components":[{"type":"text","id":"t1","text":"说明"},{"type":"error","fieldId":"t1","message":"错误"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"error","fieldId":"missing_field","message":"错误"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            // select 选项不足 2 个、重复 optionId、嵌套对象或非法 defaultOptionId
            """{"revision":1,"title":"登录","components":[{"type":"select","id":"s","label":"单选","options":[{"id":"a","label":"仅一项"}]},{"type":"button","label":"确定","actionId":"ok","submitFields":["s"]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"select","id":"s","label":"单选","defaultOptionId":"none","options":[{"id":"a","label":"A"},{"id":"b","label":"B"}]},{"type":"button","label":"确定","actionId":"ok","submitFields":["s"]}]}""",
            // 二维码 / 远程图片等超出范围组件
            """{"revision":1,"title":"登录","components":[{"type":"image","url":"https://cdn.example.com/qr.png"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}""",
            """{"revision":1,"title":"登录","components":[{"type":"qrCode","payload":"abc"},{"type":"button","label":"确定","actionId":"ok","submitFields":[]}]}"""
        )

        for (raw in rejectedDocuments) {
            val result = runCatching { LoginUiDocumentParser.parse(JSONObject(raw)) }
            assertTrue("应当拒绝不安全的 UI 文档声明：\n$raw", result.isFailure)
        }
    }

    // 场景 4、5、6、7、8、10、11、21：表单草稿状态校验、密码显隐、验证码敏感擦除、submitFields 裁剪与非持久化保证
    @Test
    fun formDraftValidationSecretScrubbingRevisionIsolationAndNonPersistentGuarantees() {
        val rev1 = LoginUiDocumentParser.parse(
            JSONObject(
                """
                {
                  "revision": 1,
                  "title": "表单状态测试",
                  "components": [
                    { "type": "textField", "id": "email", "label": "邮箱", "required": true, "maxLength": 20, "inputType": "email" },
                    { "type": "textField", "id": "phone", "label": "手机号", "required": false, "maxLength": 16, "inputType": "phone" },
                    { "type": "passwordField", "id": "password", "label": "密码", "required": true, "maxLength": 16 },
                    { "type": "codeField", "id": "otp", "label": "验证码", "required": true, "length": 6, "charset": "digits" },
                    { "type": "checkbox", "id": "remember", "label": "记住会话", "defaultChecked": false },
                    {
                      "type": "select",
                      "id": "mode",
                      "label": "认证通道",
                      "required": true,
                      "options": [
                        { "id": "ch_email", "label": "邮箱" },
                        { "id": "ch_sms", "label": "短信" }
                      ]
                    },
                    {
                      "type": "button",
                      "label": "完整提交",
                      "actionId": "submit_full",
                      "variant": "primary",
                      "submitFields": ["email", "phone", "password", "otp", "remember", "mode"]
                    },
                    {
                      "type": "button",
                      "label": "放弃输入",
                      "actionId": "abort",
                      "variant": "text",
                      "submitFields": []
                    }
                  ]
                }
                """.trimIndent()
            )
        )

        val draft = ScriptLoginFormDraftState(taskId = 42L, document = rev1)

        // 场景 21：所有敏感表单与状态对象均不得实现 Serializable / Parcelable，toString 固定脱敏
        assertFalse(Serializable::class.java.isAssignableFrom(draft.javaClass))
        assertFalse(Parcelable::class.java.isAssignableFrom(draft.javaClass))
        assertFalse(Serializable::class.java.isAssignableFrom(rev1.javaClass))
        assertFalse(Parcelable::class.java.isAssignableFrom(rev1.javaClass))

        // 场景 5：必填缺失、邮箱格式非法、长度超限、验证码非数字或位数不符均在宿主侧直接拦截
        val emptyAttempt = draft.prepareActionSubmission(42L, 1, "submit_full")
        assertTrue(emptyAttempt is ScriptFormActionPreparation.BlockedByLocalValidation)
        assertEquals(setOf("email", "password", "otp", "mode"), draft.localFieldErrors.keys)

        draft.textFieldStateFor("email").setTextAndPlaceCursorAtEnd("not-an-email")
        draft.textFieldStateFor("phone").setTextAndPlaceCursorAtEnd("abc-invalid")
        draft.textFieldStateFor("password").setTextAndPlaceCursorAtEnd("this-password-is-longer-than-16")
        draft.textFieldStateFor("otp").setTextAndPlaceCursorAtEnd("12ab56")
        draft.setSelectOption("mode", "ch_sms")

        // 场景 6：密码显隐切换与后台/提交前自动重新遮挡
        assertEquals(false, draft.passwordVisibility["password"])
        draft.togglePasswordVisibility("password")
        assertEquals(true, draft.passwordVisibility["password"])
        assertFalse(draft.toString().contains("this-password-is-longer-than-16"))
        assertFalse(draft.toString().contains("12ab56"))

        val invalidAttempt = draft.prepareActionSubmission(42L, 1, "submit_full")
        assertTrue(invalidAttempt is ScriptFormActionPreparation.BlockedByLocalValidation)
        // 提交尝试时已自动重新隐藏明文密码显示
        assertEquals(false, draft.passwordVisibility["password"])
        assertEquals(setOf("email", "phone", "password", "otp"), draft.localFieldErrors.keys)

        // 场景 8：点击 submitFields: [] 的“放弃输入”按钮时，即使必填字段未通过，也立即可触发且不携带任何敏感值
        val abortPrep = draft.prepareActionSubmission(42L, 1, "abort")
        assertTrue(abortPrep is ScriptFormActionPreparation.ReadyToSubmit)
        assertTrue((abortPrep as ScriptFormActionPreparation.ReadyToSubmit).rawValues.isEmpty())

        // 修正为合法输入后通过宿主前置检查
        draft.textFieldStateFor("email").setTextAndPlaceCursorAtEnd("a@b.test")
        draft.textFieldStateFor("phone").setTextAndPlaceCursorAtEnd("+86 1380000")
        draft.textFieldStateFor("password").setTextAndPlaceCursorAtEnd("DemoPass123")
        draft.textFieldStateFor("otp").setTextAndPlaceCursorAtEnd("654321")
        draft.setCheckbox("remember", true)

        // 旧 revision 或错误 taskId 立即拒绝
        assertEquals(
            ScriptFormActionPreparation.RejectedStaleContext,
            draft.prepareActionSubmission(expectedTaskId = 99L, expectedRevision = 1, actionId = "submit_full")
        )
        assertEquals(
            ScriptFormActionPreparation.RejectedStaleContext,
            draft.prepareActionSubmission(expectedTaskId = 42L, expectedRevision = 2, actionId = "submit_full")
        )

        val ready = draft.prepareActionSubmission(42L, 1, "submit_full") as ScriptFormActionPreparation.ReadyToSubmit
        try {
            assertEquals("a@b.test", String(ready.rawValues.getValue("email")))
            assertEquals("DemoPass123", String(ready.rawValues.getValue("password")))
            assertEquals("654321", String(ready.rawValues.getValue("otp")))
            assertEquals("true", String(ready.rawValues.getValue("remember")))
            assertEquals("ch_sms", String(ready.rawValues.getValue("mode")))
        } finally {
            ready.rawValues.values.forEach { it.fill('\u0000') }
        }

        // 场景 7、10、11：收到新 revision 或切换任务时，scrubAllInputs 立即清空旧密码、旧验证码及文本缓冲
        draft.scrubAllInputs()
        assertEquals("", draft.textFieldStateFor("password").text.toString())
        assertEquals("", draft.textFieldStateFor("otp").text.toString())
        assertEquals("", draft.textFieldStateFor("email").text.toString())
        assertFalse(draft.hasAnyUserModifiedInput())
    }

    // 场景 15、18、20、21：直接安装打包产物 login-script-demo-0.2.0.flowtone，完成离线演示与可恢复错误重提闭环
    @Test
    fun packagedFlowtoneArchiveOfflineDemoResubmitRotationReattachAndNetworkRecoverableFlow() =
        withUiHarness { harness ->
            val packagedFile = File(findRepoRoot(), "build/extensions/login-script-demo-0.2.0.flowtone")
            val installed: InstalledExtension = if (packagedFile.isFile) {
                packagedFile.inputStream().use { input ->
                    harness.installer.install(packagedFile.name, input)
                }
            } else {
                harness.installRepoExtension("login-script-demo")
            }

            // 1. 运行完全离线 UI 演示方法：错误账密 -> 更新文档显示 error -> 重新提交正确虚构账密 ->
            //    错误 6 位验证码 -> 更新文档显示验证码 error -> 重新提交 123456 -> 凭据交接保存
            val offlineMethod = ExtensionLoginMethodIdentity(installed.manifest.id, "script_offline_ui_demo")
            val taskId = harness.coordinator.attachOrStartLogin(offlineMethod)
            val rev1State = harness.awaitReadyInteracting()
            assertEquals(taskId, rev1State.taskId)
            assertEquals(1, rev1State.document.revision)
            assertEquals("离线声明式登录演示", rev1State.document.title)
            assertFalse(Serializable::class.java.isAssignableFrom(rev1State.javaClass))
            assertFalse(Serializable::class.java.isAssignableFrom(rev1State.contract.javaClass))
            assertFalse(Parcelable::class.java.isAssignableFrom(BoundScriptLoginContract::class.java))

            // 模拟配置旋转重新附着：返回同一 taskId，不取消活跃一次性 Login Isolate
            val reattachedId = harness.coordinator.attachOrStartLogin(offlineMethod)
            assertEquals(taskId, reattachedId)

            // 首次提交错误虚构密码，验证脚本返回 revision=2 且携带 error 组件（表单级 + password 字段级）
            val draft1 = ScriptLoginFormDraftState(taskId, rev1State.document)
            draft1.textFieldStateFor("email").setTextAndPlaceCursorAtEnd("demo@example.test")
            draft1.textFieldStateFor("password").setTextAndPlaceCursorAtEnd("wrong-demo-pass")
            draft1.setSelectOption("verify_channel", "sms_otp")
            draft1.setCheckbox("issue_device_cookie", false)
            val sub1 = draft1.prepareActionSubmission(taskId, 1, "submit_demo_account")
                as ScriptFormActionPreparation.ReadyToSubmit
            assertEquals(
                ScriptEventDispatchResult.Dispatched,
                harness.coordinator.submitScriptUserEvent(taskId, sub1.documentRevision, sub1.actionId, sub1.rawValues)
            )
            // revision 演进时擦除旧草稿
            draft1.scrubAllInputs()

            val rev2State = harness.awaitReadyInteracting(minRevision = 2)
            assertEquals(2, rev2State.document.revision)
            val rev2Errors = rev2State.document.components.filterIsInstance<LoginUiComponent.ErrorMessage>()
            assertEquals(2, rev2Errors.size)
            assertTrue(rev2Errors.any { it.fieldId == null && it.message.contains("demo@example.test") })
            assertTrue(rev2Errors.any { it.fieldId == "password" })

            // 在 revision=2 上重新提交正确的虚构账密，且取消勾选可选设备 Cookie（验证布尔 false 传输）
            val draft2 = ScriptLoginFormDraftState(taskId, rev2State.document)
            assertEquals("", draft2.textFieldStateFor("password").text.toString())
            assertEquals(false, draft2.checkboxValues["issue_device_cookie"])
            assertEquals("sms_otp", draft2.selectValues["verify_channel"])
            draft2.textFieldStateFor("email").setTextAndPlaceCursorAtEnd("demo@example.test")
            draft2.textFieldStateFor("password").setTextAndPlaceCursorAtEnd("demo-pass-1234")
            val sub2 = draft2.prepareActionSubmission(taskId, 2, "submit_demo_account")
                as ScriptFormActionPreparation.ReadyToSubmit
            assertEquals(
                ScriptEventDispatchResult.Dispatched,
                harness.coordinator.submitScriptUserEvent(taskId, sub2.documentRevision, sub2.actionId, sub2.rawValues)
            )
            draft2.scrubAllInputs()

            // 进入 revision=3 二次验证码步骤，先提交错误的 6 位数字 000000 模拟验证码错误
            val rev3State = harness.awaitReadyInteracting(minRevision = 3)
            assertEquals("模拟二次验证码校验", rev3State.document.title)
            val draft3 = ScriptLoginFormDraftState(taskId, rev3State.document)
            draft3.textFieldStateFor("otp_code").setTextAndPlaceCursorAtEnd("000000")
            val sub3 = draft3.prepareActionSubmission(taskId, 3, "verify_demo_otp")
                as ScriptFormActionPreparation.ReadyToSubmit
            assertEquals(
                ScriptEventDispatchResult.Dispatched,
                harness.coordinator.submitScriptUserEvent(taskId, sub3.documentRevision, sub3.actionId, sub3.rawValues)
            )
            draft3.scrubAllInputs()

            // 进入 revision=4，展示绑定到 otp_code 的脚本错误，随后重新提交正确虚构验证码 123456
            val rev4State = harness.awaitReadyInteracting(minRevision = 4)
            val otpErr = rev4State.document.components
                .filterIsInstance<LoginUiComponent.ErrorMessage>()
                .single()
            assertEquals("otp_code", otpErr.fieldId)
            val draft4 = ScriptLoginFormDraftState(taskId, rev4State.document)
            assertEquals("", draft4.textFieldStateFor("otp_code").text.toString())
            draft4.textFieldStateFor("otp_code").setTextAndPlaceCursorAtEnd("123456")
            val sub4 = draft4.prepareActionSubmission(taskId, 4, "verify_demo_otp")
                as ScriptFormActionPreparation.ReadyToSubmit
            assertEquals(
                ScriptEventDispatchResult.Dispatched,
                harness.coordinator.submitScriptUserEvent(taskId, sub4.documentRevision, sub4.actionId, sub4.rawValues)
            )
            draft4.scrubAllInputs()

            val confirmState = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            assertTrue(harness.engineFactory.createdBridges.single().isClosed)
            // 因取消勾选了 issue_device_cookie（false），仅产出必填的 token.access 1 个字段
            assertEquals(1, confirmState.stagedFieldCount)
            assertEquals(0, harness.contextInvalidations.get())

            val saved = harness.coordinator.confirmSaveNewAccount(taskId, "离线演示虚构账户").getOrThrow()
            assertEquals(1, harness.contextInvalidations.get())
            val savedTok = harness.secretStore.readNamed(
                saved.id,
                NamedSecretField("token.access", NamedSecretType.Token)
            ) as CredentialSecretReadResult.Available
            assertEquals("demo_offline_script_token_v0160", savedTok.plaintext)
            assertEquals(
                CredentialSecretReadResult.NotConfigured,
                harness.secretStore.readNamed(
                    saved.id,
                    NamedSecretField("cookie.device_session", NamedSecretType.Cookie)
                )
            )
            assertNull(saved.oauthBinding)
            assertTrue(harness.grantRepository.grantsForCredentialSource(saved.id).isEmpty())

            // 2. 验证网络登录方法的可恢复服务端错误（recoverable = true）重提与远程身份核验闭环
            var attemptCount = 0
            harness.httpHandlers["https://auth.script-music.example.test/v1/session/start"] = {
                attemptCount += 1
                if (attemptCount == 1) {
                    jsonResponse(
                        422,
                        """{"recoverable":true,"fieldId":"password","message":"密码校验未通过，请重新输入"}"""
                    )
                } else {
                    jsonResponse(200, """{"access_token":"recovered_net_tok_1"}""")
                }
            }
            harness.httpHandlers["https://api.script-music.example.test/v1/account/profile"] = {
                jsonResponse(
                    200,
                    """{"account":{"id":"net_u_2","display_name":"Recovered User","avatar_url":null}}"""
                )
            }

            val netTask = harness.coordinator.startLogin(
                ExtensionLoginMethodIdentity(installed.manifest.id, "script_password_2fa")
            )
            val netRev1 = harness.awaitReadyInteracting(minRevision = 1)
            val netDraft1 = ScriptLoginFormDraftState(netTask, netRev1.document)
            netDraft1.textFieldStateFor("email").setTextAndPlaceCursorAtEnd("listener@example.test")
            netDraft1.textFieldStateFor("password").setTextAndPlaceCursorAtEnd("first-try")
            val netSub1 = netDraft1.prepareActionSubmission(netTask, 1, "submit_credentials")
                as ScriptFormActionPreparation.ReadyToSubmit
            harness.coordinator.submitScriptUserEvent(netTask, 1, "submit_credentials", netSub1.rawValues)

            val netRev2 = harness.awaitReadyInteracting(minRevision = 2)
            assertTrue(
                netRev2.document.components
                    .filterIsInstance<LoginUiComponent.ErrorMessage>()
                    .any { it.fieldId == "password" }
            )
            val netDraft2 = ScriptLoginFormDraftState(netTask, netRev2.document)
            netDraft2.textFieldStateFor("email").setTextAndPlaceCursorAtEnd("listener@example.test")
            netDraft2.textFieldStateFor("password").setTextAndPlaceCursorAtEnd("second-try")
            val netSub2 = netDraft2.prepareActionSubmission(netTask, 2, "submit_credentials")
                as ScriptFormActionPreparation.ReadyToSubmit
            harness.coordinator.submitScriptUserEvent(netTask, 2, "submit_credentials", netSub2.rawValues)

            val netConfirm = harness.awaitState<LoginExecutionState.AwaitingSaveConfirmation>()
            assertEquals("net_u_2", netConfirm.verifiedIdentity?.remoteAccountId)
            assertNotNull(StagedLoginSecrets::class)
            assertNotNull(SensitiveCharBuffer::class)
        }

    // --- 轻量 Node `node:vm` 隔离测试夹具 ---

    private class SimpleNodeBridge(workerFile: File) : LoginJsEngineBridge {
        private val closedFlag = AtomicBoolean(false)
        private val writeLock = Any()
        private val evalSeq = AtomicLong(0L)
        private val pending = ConcurrentHashMap<Long, CompletableDeferred<String>>()
        private val callbackExecutor = Executors.newSingleThreadExecutor()
        @Volatile private var portName: String? = null
        @Volatile private var handler: ((String) -> Unit)? = null

        private val process: Process = ProcessBuilder("node", workerFile.absolutePath)
            .redirectErrorStream(false)
            .start()

        val isClosed: Boolean get() = closedFlag.get()

        init {
            Thread(
                {
                    runCatching {
                        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                val json = runCatching { JSONObject(line) }.getOrNull() ?: continue
                                when (json.optString("kind")) {
                                    "js_to_host" -> {
                                        val data = json.optString("data")
                                        val cb = handler
                                        if (cb != null && !closedFlag.get()) {
                                            runCatching { callbackExecutor.execute { if (!closedFlag.get()) cb(data) } }
                                        }
                                    }
                                    "eval_ok" -> pending.remove(json.optLong("evalId"))?.complete(json.optString("value"))
                                    "eval_err" -> pending.remove(json.optLong("evalId"))
                                        ?.completeExceptionally(IllegalStateException(json.optString("error")))
                                }
                            }
                        }
                    }
                    pending.keys.toList().forEach { id ->
                        pending.remove(id)?.completeExceptionally(IllegalStateException("closed"))
                    }
                },
                "ui-test-node-stdout"
            ).apply { isDaemon = true }.start()
        }

        override fun bindMessagePort(portName: String, onMessageFromJs: (String) -> Unit) {
            this.portName = portName
            this.handler = onMessageFromJs
        }

        override fun postMessageToJs(message: String) {
            val p = portName ?: return
            send(JSONObject().put("cmd", "port_to_js").put("port", p).put("data", message))
        }

        override suspend fun evaluateJavaScript(script: String, timeoutMillis: Long): String {
            val id = evalSeq.incrementAndGet()
            val def = CompletableDeferred<String>()
            pending[id] = def
            if (!send(JSONObject().put("cmd", "eval").put("evalId", id).put("code", script))) {
                pending.remove(id)
                throw IllegalStateException("closed")
            }
            return try {
                withTimeout(timeoutMillis) { def.await() }
            } finally {
                pending.remove(id)
            }
        }

        override fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            handler = null
            pending.keys.toList().forEach { id ->
                pending.remove(id)?.completeExceptionally(IllegalStateException("closed"))
            }
            runCatching { process.outputStream.close() }
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
            callbackExecutor.shutdownNow()
        }

        private fun send(json: JSONObject): Boolean = synchronized(writeLock) {
            if (closedFlag.get() || !process.isAlive) return false
            return runCatching {
                process.outputStream.write((json.toString() + "\n").toByteArray(StandardCharsets.UTF_8))
                process.outputStream.flush()
                true
            }.getOrDefault(false)
        }
    }

    private class SimpleNodeFactory(rootDir: File) : LoginJsEngineFactory, AutoCloseable {
        val createdBridges = Collections.synchronizedList(mutableListOf<SimpleNodeBridge>())
        private val workerFile = File(rootDir, "ui-worker.js").apply {
            writeText(
                """
                const vm = require('node:vm');
                const readline = require('node:readline');
                const ports = new Map();
                const send = (o) => process.stdout.write(JSON.stringify(o) + '\n');
                const g = Object.create(null);
                g.android = Object.freeze({
                  async getNamedPort(n) {
                    const k = String(n);
                    if (!ports.has(k)) {
                      ports.set(k, { onmessage: null, postMessage(d) { send({ kind: 'js_to_host', port: k, data: String(d) }); } });
                    }
                    return ports.get(k);
                  }
                });
                const ctx = vm.createContext(g);
                vm.runInContext('globalThis.android = android;', ctx);
                readline.createInterface({ input: process.stdin, crlfDelay: Infinity }).on('line', (line) => {
                  if (!line) return;
                  const m = JSON.parse(line);
                  if (m.cmd === 'port_to_js') {
                    setImmediate(() => { const p = ports.get(String(m.port)); if (p && typeof p.onmessage === 'function') p.onmessage({ data: m.data }); });
                  } else if (m.cmd === 'eval') {
                    Promise.resolve().then(() => vm.runInContext(m.code, ctx)).then(
                      (v) => send({ kind: 'eval_ok', evalId: m.evalId, value: v == null ? '' : String(v) }),
                      (e) => send({ kind: 'eval_err', evalId: m.evalId, error: String((e && e.message) || e) })
                    );
                  }
                });
                """.trimIndent(),
                StandardCharsets.UTF_8
            )
        }

        override suspend fun createBridge(): LoginJsEngineBridge =
            SimpleNodeBridge(workerFile).also(createdBridges::add)

        override fun close() {
            createdBridges.forEach { runCatching { it.close() } }
        }
    }

    private class UiTestHarness(val rootDir: File) : AutoCloseable {
        val installer = ExtensionPackageInstaller(File(rootDir, "extensions"))
        val configStore = ExtensionConfigStore(File(rootDir, "configs"))
        val grantStore = CredentialGrantStore(File(rootDir, "grants"))
        val sourceStore = CredentialSourceStore(File(rootDir, "sources"))
        val contextInvalidations = AtomicInteger(0)
        val httpHandlers = ConcurrentHashMap<String, suspend (ExtensionHttpRequest) -> ExtensionHttpResponse>()

        private val secretKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val secretStore = CredentialSecretStore(
            File(rootDir, "secrets"),
            object : CredentialSecretKeyProvider {
                override fun getExistingKey(): SecretKey = secretKey
                override fun getOrCreateKey(): SecretKey = secretKey
                override fun recreateKey(): SecretKey = secretKey
            }
        )
        val sourceRepository = CredentialSourceRepository(sourceStore, secretStore, grantStore)
        val grantRepository = CredentialGrantRepository(grantStore, sourceRepository)
        val gateway = ExtensionNetworkGateway(
            transport = { request, authorizeUrl ->
                authorizeUrl(request.url)
                httpHandlers[request.url]?.invoke(request) ?: jsonResponse(404, "{}")
            },
            logger = { _, _ -> }
        )
        val engineFactory = SimpleNodeFactory(rootDir)
        val scriptSessionFactory = DefaultScriptLoginSessionFactory(
            engineFactory = engineFactory,
            gateway = gateway,
            configStore = configStore,
            dispatcher = Dispatchers.IO
        )
        val coordinator = LoginExecutionCoordinator(
            sourceRepository = sourceRepository,
            installedExtensions = { installer.scan() },
            onAccountContextChanged = { contextInvalidations.incrementAndGet() },
            grantRepository = grantRepository,
            identityVerifier = StagedLoginIdentityVerifier(gateway = gateway),
            configStore = configStore,
            scriptSessionFactory = scriptSessionFactory,
            verificationDispatcher = Dispatchers.IO
        )

        fun installRepoExtension(folderName: String): InstalledExtension {
            val dir = File(findRepoRoot(), "extensions/$folderName")
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                dir.walkTopDown().filter(File::isFile).forEach { file ->
                    zip.putNextEntry(ZipEntry(file.relativeTo(dir).invariantSeparatorsPath))
                    zip.write(file.readBytes())
                    zip.closeEntry()
                }
            }
            return installer.install("$folderName.flowtone", ByteArrayInputStream(out.toByteArray()))
        }

        suspend fun awaitReadyInteracting(minRevision: Int = 1): LoginExecutionState.ScriptInteracting =
            withTimeout(8_000) {
                coordinator.state.first { candidate ->
                    candidate is LoginExecutionState.ScriptInteracting &&
                        !candidate.isSubmittingEvent &&
                        candidate.document.revision >= minRevision
                } as LoginExecutionState.ScriptInteracting
            }

        suspend inline fun <reified S : LoginExecutionState> awaitState(): S =
            withTimeout(8_000) {
                coordinator.state.first { it is S } as S
            }

        override fun close() {
            coordinator.close()
            engineFactory.close()
            rootDir.deleteRecursively()
        }
    }

    private fun withUiHarness(block: suspend (UiTestHarness) -> Unit) {
        val dir = Files.createTempDirectory("flowtone-script-6e2-ui-test").toFile()
        UiTestHarness(dir).use { harness ->
            runBlocking { block(harness) }
        }
    }

    companion object {
        private fun jsonResponse(code: Int, body: String): ExtensionHttpResponse =
            ExtensionHttpResponse(
                statusCode = code,
                headers = mapOf("Content-Type" to listOf("application/json")),
                body = body.toByteArray(StandardCharsets.UTF_8)
            )

        private fun findRepoRoot(): File {
            var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
            while (dir != null) {
                if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile) {
                    return dir
                }
                dir = dir.parentFile
            }
            error("无法定位仓库根目录")
        }
    }
}
