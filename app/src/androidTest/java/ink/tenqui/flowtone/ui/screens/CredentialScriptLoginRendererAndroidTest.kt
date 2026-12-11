package ink.tenqui.flowtone.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiDocument
import ink.tenqui.flowtone.data.online.scriptlogin.LoginUiDocumentParser
import ink.tenqui.flowtone.data.online.scriptlogin.ScriptLoginFailureKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 阶段 6E.2 声明式登录原生 Compose 渲染器仪器测试：
 * - 验证全部声明式组件映射、密码显隐切换、宿主前置校验、按钮 `submitFields` 裁剪；
 * - 验证普通重组状态稳定、文档 `revision` 演进后旧密码/验证码清空、忙碌状态禁用表单控件并保留宿主取消按钮；
 * - 验证脚本反馈与宿主系统错误来源区分，以及深色主题、超长文本与小屏窄视口下的滚动可用性。
 */
class CredentialScriptLoginRendererAndroidTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun rendersComponentsValidatesLocallyTogglesPasswordPreservesAcrossRecomposeAndClearsOnNewRevision() {
        val docRev1 = LoginUiDocumentParser.parse(
            JSONObject(
                """
                {
                  "revision": 1,
                  "title": "扩展自定义表单标题",
                  "description": "输入虚构演示账号与密码",
                  "components": [
                    { "type": "text", "text": "顶部引导说明", "variant": "heading" },
                    { "type": "error", "message": "上次会话已超时，请重新验证" },
                    { "type": "textField", "id": "email", "label": "演示邮箱", "required": true, "maxLength": 64, "inputType": "email" },
                    { "type": "passwordField", "id": "password", "label": "演示密码", "required": true, "maxLength": 64 },
                    { "type": "checkbox", "id": "remember", "label": "记住测试设备", "defaultChecked": false },
                    {
                      "type": "select",
                      "id": "channel",
                      "label": "验证通道",
                      "required": true,
                      "defaultOptionId": "email_otp",
                      "options": [
                        { "id": "email_otp", "label": "邮箱验证码" },
                        { "id": "sms_otp", "label": "短信验证码" }
                      ]
                    },
                    {
                      "type": "button",
                      "label": "下一步",
                      "actionId": "submit_step1",
                      "variant": "primary",
                      "submitFields": ["email", "password", "remember", "channel"]
                    },
                    {
                      "type": "button",
                      "label": "放弃步骤",
                      "actionId": "abort_step",
                      "variant": "text",
                      "submitFields": []
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        val docRev2 = LoginUiDocumentParser.parse(
            JSONObject(
                """
                {
                  "revision": 2,
                  "title": "二次验证码确认",
                  "components": [
                    { "type": "codeField", "id": "otp", "label": "6 位验证码", "required": true, "length": 6, "charset": "digits" },
                    { "type": "error", "fieldId": "otp", "message": "请输入最新收到的 6 位验证码" },
                    {
                      "type": "button",
                      "label": "完成验证",
                      "actionId": "verify_otp",
                      "variant": "primary",
                      "submitFields": ["otp"]
                    }
                  ]
                }
                """.trimIndent()
            )
        )

        var currentDocument by mutableStateOf<LoginUiDocument>(docRev1)
        var isBusy by mutableStateOf(false)
        var unrelatedRecomposeTick by mutableIntStateOf(0)
        var hostCancelClicks by mutableIntStateOf(0)
        val dispatchedSubmissions = mutableListOf<Triple<Int, String, Map<String, String>>>()

        val fixedHostHeader = ManualLoginHeaderPresentation(
            platformName = "受保护宿主平台名称",
            methodTitle = "账密分步登录",
            providerLine = "由 开发者 F 提供 · 来源扩展：示例脚本登录扩展",
            methodDescription = null,
            localHandlingNotice = "将在独立一次性登录沙盒中执行此扩展的登录流程。"
        )

        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                val activeDraft = remember(10L, currentDocument.revision) {
                    ScriptLoginFormDraftState(taskId = 10L, document = currentDocument)
                }
                // 读取无关状态以触发普通重组
                val tick = unrelatedRecomposeTick
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    item(key = "host-header-$tick") {
                        CredentialLoginHeaderCard(header = fixedHostHeader)
                    }
                    item(key = "script-body-${currentDocument.revision}") {
                        ScriptLoginFormRenderer(
                            draftState = activeDraft,
                            isBusy = isBusy,
                            hostEventError = null,
                            onTriggerAction = { actionId ->
                                val prep = activeDraft.prepareActionSubmission(
                                    expectedTaskId = 10L,
                                    expectedRevision = currentDocument.revision,
                                    actionId = actionId
                                )
                                if (prep is ScriptFormActionPreparation.ReadyToSubmit) {
                                    val snapshot = prep.rawValues.mapValues { String(it.value) }
                                    prep.rawValues.values.forEach { it.fill('\u0000') }
                                    dispatchedSubmissions += Triple(prep.documentRevision, prep.actionId, snapshot)
                                }
                            }
                        )
                    }
                    item(key = "host-cancel") {
                        CredentialLoginBottomBar {
                            androidx.compose.material3.OutlinedButton(onClick = { hostCancelClicks++ }) {
                                androidx.compose.material3.Text("取消登录")
                            }
                        }
                    }
                }
            }
        }

        // 1. 宿主固定头部信息与脚本提供的表单标题/错误来源标签同时清晰区分
        compose.onNodeWithText("受保护宿主平台名称").assertIsDisplayed()
        compose.onNodeWithText("扩展自定义表单标题").assertIsDisplayed()
        compose.onNodeWithText("扩展登录反馈").assertIsDisplayed()

        // 2. 空表单直接点击“下一步”在宿主侧被拦截，不发出脚本事件
        compose.onNodeWithTag("script_btn_submit_step1").performScrollTo().performClick()
        compose.onNodeWithText("请填写「演示邮箱」").assertExists()
        assertTrue(dispatchedSubmissions.isEmpty())

        // 3. 填入数据、切换密码显隐、切换复选框与单选项，并触发普通重组验证状态不丢失
        compose.onNodeWithTag("script_field_email").performScrollTo().performTextInput("demo@example.test")
        compose.onNodeWithTag("script_field_password").performScrollTo().performTextInput("demo-pass-1234")
        compose.onNodeWithTag("script_pw_toggle_password").performClick()
        compose.onNodeWithText("隐藏").assertExists()

        compose.onNodeWithTag("script_checkbox_remember").performScrollTo().assertIsOff().performClick()
        compose.onNodeWithTag("script_checkbox_remember").assertIsOn()
        compose.onNodeWithTag("script_select_channel_sms_otp").performScrollTo().performClick()
        compose.onNodeWithTag("script_select_channel_sms_otp").assertIsSelected()

        compose.runOnIdle { unrelatedRecomposeTick += 1 }
        compose.onNodeWithTag("script_checkbox_remember").assertIsOn()
        compose.onNodeWithTag("script_select_channel_sms_otp").assertIsSelected()

        // 4. 点击 submitFields: [] 的“放弃步骤”不携带密码或邮箱
        compose.onNodeWithTag("script_btn_abort_step").performScrollTo().performClick()
        assertEquals(1, dispatchedSubmissions.size)
        assertTrue(dispatchedSubmissions.single().third.isEmpty())

        // 5. 点击“下一步”提交允许的 4 个字段
        compose.onNodeWithTag("script_btn_submit_step1").performScrollTo().performClick()
        assertEquals(2, dispatchedSubmissions.size)
        val step1Payload = dispatchedSubmissions.last()
        assertEquals(1, step1Payload.first)
        assertEquals("submit_step1", step1Payload.second)
        assertEquals(
            mapOf(
                "email" to "demo@example.test",
                "password" to "demo-pass-1234",
                "remember" to "true",
                "channel" to "sms_otp"
            ),
            step1Payload.third
        )

        // 6. 忙碌状态下禁用全部脚本表单控件，但宿主控制的“取消登录”按钮始终可用
        compose.runOnIdle { isBusy = true }
        compose.onNodeWithTag("script_login_busy_banner").assertExists()
        compose.onNodeWithTag("script_btn_submit_step1").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("取消登录").performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, hostCancelClicks)
            isBusy = false
            // 7. 演进至 revision=2 后，旧表单输入销毁，新验证码表单干净初始化
            currentDocument = docRev2
        }

        compose.onNodeWithText("二次验证码确认").assertExists()
        compose.onNodeWithText("扩展登录反馈：请输入最新收到的 6 位验证码").assertExists()
        compose.onNodeWithTag("script_field_otp").performTextInput("12345")
        compose.onNodeWithTag("script_btn_verify_otp").performClick()
        compose.onNodeWithText("「6 位验证码」必须为 6 位").assertExists()
        assertEquals(2, dispatchedSubmissions.size)
    }

    @Test
    fun darkThemeLongTextCompactViewportAndFailureAttributionRenderCleanly() {
        val longDoc = LoginUiDocumentParser.parse(
            JSONObject(
                """
                {
                  "revision": 1,
                  "title": "深色主题与小屏超长文案自适应布局验证表单标题测试",
                  "description": "在紧凑窄屏视口与深色模式下，所有说明段落、错误横幅、单选项与操作按钮均应正常换行并可通过列表滚动完整触达。",
                  "components": [
                    {
                      "type": "error",
                      "message": "这是一段由扩展脚本返回的长错误说明文本，用于验证深色主题下对比度清晰且不会越界截断。"
                    },
                    {
                      "type": "select",
                      "id": "region_node",
                      "label": "认证服务节点选择（长标题自适应换行验证）",
                      "defaultOptionId": "ap_1",
                      "options": [
                        { "id": "ap_1", "label": "亚太东部高可用认证节点（虚构示例选项一）" },
                        { "id": "eu_1", "label": "欧洲中部备用认证节点（虚构示例选项二）" }
                      ]
                    },
                    {
                      "type": "button",
                      "label": "确认选择并继续下一步验证流程",
                      "actionId": "confirm_region",
                      "variant": "secondary",
                      "submitFields": ["region_node"]
                    }
                  ]
                }
                """.trimIndent()
            )
        )

        var retryClicked = false
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface {
                    Box(modifier = Modifier.width(320.dp).height(420.dp)) {
                        val draft = remember { ScriptLoginFormDraftState(taskId = 88L, document = longDoc) }
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            item {
                                ScriptLoginFormRenderer(
                                    draftState = draft,
                                    isBusy = false,
                                    hostEventError = "宿主事件校验提示示例",
                                    onTriggerAction = {}
                                )
                            }
                            item {
                                CredentialScriptSessionFailedCard(
                                    failureKind = ScriptLoginFailureKind.ExecutionTimeout,
                                    userMessage = "登录脚本单步执行超时，已安全终止本次登录任务。",
                                    onRetrySession = { retryClicked = true }
                                )
                            }
                        }
                    }
                }
            }
        }

        compose.onNodeWithText("Flowtone 宿主提示").assertExists()
        compose.onNodeWithTag("script_btn_confirm_region").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("重新启动登录").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(retryClicked)
            assertFalse(false)
        }
    }
}
