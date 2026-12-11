package ink.tenqui.flowtone.data.online.scriptlogin

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

internal object LoginUiProtocolLimits {
    const val MaxUiDocumentJsonBytes = 32 * 1024
    const val MaxUiRevision = 10_000
    const val MaxComponents = 16
    const val MaxTitleLength = 80
    const val MaxDescriptionLength = 300
    const val MaxTextContentLength = 500
    const val MaxErrorMessageLength = 240
    const val MaxComponentIdLength = 64
    const val MaxLabelLength = 80
    const val MaxButtonLabelLength = 60
    const val MaxPlaceholderLength = 120
    const val DefaultFieldMaxLength = 256
    const val MaxFieldMaxLength = 512
    const val MinCodeLength = 4
    const val MaxCodeExactLength = 16
    const val DefaultCodeMaxLength = 12
    const val MaxCodeMaxLength = 32
    const val MinSelectOptions = 2
    const val MaxSelectOptions = 12
    const val MaxSelectOptionLabelLength = 80
    const val MaxEventFields = 16
    const val MaxEventFieldValueChars = 4_096
    const val MaxEventPayloadBytes = 32 * 1024
    const val MaxCompletePayloadBytes = 64 * 1024
    const val MaxFailureMessageLength = 160
}

internal enum class LoginUiTextVariant(val wireValue: String) {
    Normal("normal"),
    Secondary("secondary"),
    Heading("heading");

    companion object {
        fun fromWire(raw: String): LoginUiTextVariant? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

internal enum class LoginUiTextInputType(val wireValue: String) {
    Text("text"),
    Email("email"),
    Username("username"),
    Number("number"),
    Phone("phone");

    companion object {
        fun fromWire(raw: String): LoginUiTextInputType? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

internal enum class LoginUiCodeCharset(val wireValue: String) {
    Digits("digits"),
    Alphanumeric("alphanumeric");

    companion object {
        fun fromWire(raw: String): LoginUiCodeCharset? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

internal enum class LoginUiButtonVariant(val wireValue: String) {
    Primary("primary"),
    Secondary("secondary"),
    Text("text");

    companion object {
        fun fromWire(raw: String): LoginUiButtonVariant? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

internal data class LoginUiSelectOption(
    val id: String,
    val label: String
)

/**
 * 扁平、纵向排列的声明式登录界面组件模型：
 * - 扩展仅声明内容与交互语义，所有视觉布局、主题配色、输入法行为与安全边界由 Flowtone Host 控制；
 * - 严禁 HTML/Markdown 富文本、外部链接、WebView、任意类名、自定义样式/动画、敏感输入预填或嵌套布局。
 */
internal sealed interface LoginUiComponent {
    val isSensitiveInput: Boolean
        get() = false

    data class Text(
        val id: String? = null,
        val text: String,
        val variant: LoginUiTextVariant = LoginUiTextVariant.Normal
    ) : LoginUiComponent

    data class TextField(
        val id: String,
        val label: String,
        val placeholder: String? = null,
        val required: Boolean = false,
        val maxLength: Int = LoginUiProtocolLimits.DefaultFieldMaxLength,
        val inputType: LoginUiTextInputType = LoginUiTextInputType.Text
    ) : LoginUiComponent

    data class PasswordField(
        val id: String,
        val label: String,
        val placeholder: String? = null,
        val required: Boolean = false,
        val maxLength: Int = LoginUiProtocolLimits.DefaultFieldMaxLength
    ) : LoginUiComponent {
        override val isSensitiveInput: Boolean get() = true
    }

    data class CodeField(
        val id: String,
        val label: String,
        val placeholder: String? = null,
        val required: Boolean = false,
        val exactLength: Int? = null,
        val maxLength: Int = exactLength ?: LoginUiProtocolLimits.DefaultCodeMaxLength,
        val charset: LoginUiCodeCharset = LoginUiCodeCharset.Digits
    ) : LoginUiComponent {
        override val isSensitiveInput: Boolean get() = true
    }

    data class Checkbox(
        val id: String,
        val label: String,
        val defaultChecked: Boolean = false
    ) : LoginUiComponent

    data class Select(
        val id: String,
        val label: String,
        val options: List<LoginUiSelectOption>,
        val defaultOptionId: String? = null,
        val required: Boolean = false
    ) : LoginUiComponent

    data class Button(
        val actionId: String,
        val label: String,
        /**
         * 允许随该按钮动作提交的当前文档输入字段 ID 白名单：
         * - 阶段 6E.2 新协议按钮以及多按钮表单必须显式声明该列表（空集合 `[]` 表示不携带任何输入）；
         * - `null` 仅用于阶段 6E.1 纯旧版单按钮文档兼容，且隐式回退范围严格限制为旧版 `textField`/`passwordField`，绝不自动扩大到新增组件。
         */
        val submitFieldIds: Set<String>? = null,
        val variant: LoginUiButtonVariant = LoginUiButtonVariant.Primary
    ) : LoginUiComponent

    data class ErrorMessage(
        val id: String? = null,
        val message: String,
        val fieldId: String? = null
    ) : LoginUiComponent
}

internal data class LoginUiDocument(
    val revision: Int,
    val title: String,
    val description: String? = null,
    val components: List<LoginUiComponent>
) {
    val inputComponentsById: Map<String, LoginUiComponent> = buildMap {
        components.forEach { component ->
            when (component) {
                is LoginUiComponent.TextField -> put(component.id, component)
                is LoginUiComponent.PasswordField -> put(component.id, component)
                is LoginUiComponent.CodeField -> put(component.id, component)
                is LoginUiComponent.Checkbox -> put(component.id, component)
                is LoginUiComponent.Select -> put(component.id, component)
                is LoginUiComponent.Text,
                is LoginUiComponent.Button,
                is LoginUiComponent.ErrorMessage -> Unit
            }
        }
    }

    val inputFieldIds: Set<String> = LinkedHashSet(inputComponentsById.keys)

    val sensitiveFieldIds: Set<String> = inputComponentsById.entries
        .filter { it.value.isSensitiveInput }
        .mapTo(linkedSetOf()) { it.key }

    private val legacyImplicitFieldIds: Set<String> = components.mapNotNullTo(linkedSetOf()) { component ->
        when (component) {
            is LoginUiComponent.TextField -> component.id
            is LoginUiComponent.PasswordField -> component.id
            else -> null
        }
    }

    val buttonActionIds: Set<String> = components.mapNotNullTo(linkedSetOf()) { component ->
        (component as? LoginUiComponent.Button)?.actionId
    }

    fun inputComponentFor(fieldId: String): LoginUiComponent? = inputComponentsById[fieldId]

    fun allowedFieldIdsForAction(actionId: String): Set<String>? {
        val button = components
            .filterIsInstance<LoginUiComponent.Button>()
            .firstOrNull { it.actionId == actionId }
            ?: return null
        return button.submitFieldIds ?: legacyImplicitFieldIds
    }

    override fun toString(): String =
        "LoginUiDocument(revision=$revision, componentCount=${components.size})"
}

internal data class LoginUiFieldValidationFailure(
    val fieldId: String,
    val userMessage: String
)

internal object LoginUiFieldValueValidator {
    fun validateForUiSubmission(
        component: LoginUiComponent,
        chars: CharArray
    ): String? {
        return when (component) {
            is LoginUiComponent.TextField -> validateTextField(component, chars, enforceUiRules = true)
            is LoginUiComponent.PasswordField -> validatePasswordField(component, chars, enforceUiRules = true)
            is LoginUiComponent.CodeField -> validateCodeField(component, chars, enforceUiRules = true)
            is LoginUiComponent.Checkbox -> validateCheckbox(component, chars)
            is LoginUiComponent.Select -> validateSelect(component, chars, enforceUiRules = true)
            is LoginUiComponent.Text,
            is LoginUiComponent.Button,
            is LoginUiComponent.ErrorMessage -> "非可提交输入组件"
        }
    }

    fun validateForSessionBoundary(
        component: LoginUiComponent,
        chars: CharArray
    ): String? {
        return when (component) {
            is LoginUiComponent.TextField -> validateTextField(component, chars, enforceUiRules = false)
            is LoginUiComponent.PasswordField -> validatePasswordField(component, chars, enforceUiRules = false)
            is LoginUiComponent.CodeField -> validateCodeField(component, chars, enforceUiRules = false)
            is LoginUiComponent.Checkbox -> validateCheckbox(component, chars)
            is LoginUiComponent.Select -> validateSelect(component, chars, enforceUiRules = false)
            is LoginUiComponent.Text,
            is LoginUiComponent.Button,
            is LoginUiComponent.ErrorMessage -> "非可提交输入组件"
        }
    }

    private fun validateTextField(
        component: LoginUiComponent.TextField,
        chars: CharArray,
        enforceUiRules: Boolean
    ): String? {
        if (chars.any { it == '\u0000' || it.isISOControl() }) {
            return "「${component.label}」包含不支持的控制字符"
        }
        if (chars.size > component.maxLength) {
            return "「${component.label}」长度不能超过 ${component.maxLength} 个字符"
        }
        if (!enforceUiRules) return null

        val trimmed = String(chars).trim()
        if (trimmed.isEmpty()) {
            return if (component.required) "请填写「${component.label}」" else null
        }
        return when (component.inputType) {
            LoginUiTextInputType.Text -> null
            LoginUiTextInputType.Username -> {
                if (trimmed.any(Char::isWhitespace)) "「${component.label}」不能包含空白字符" else null
            }
            LoginUiTextInputType.Email -> {
                val at = trimmed.indexOf('@')
                val lastAt = trimmed.lastIndexOf('@')
                if (trimmed.any(Char::isWhitespace) || at <= 0 || at != lastAt || at >= trimmed.lastIndex) {
                    "请输入格式有效的「${component.label}」"
                } else {
                    null
                }
            }
            LoginUiTextInputType.Number -> {
                if (!trimmed.all { it in '0'..'9' }) "「${component.label}」仅允许输入数字" else null
            }
            LoginUiTextInputType.Phone -> {
                val validChars = trimmed.all { it in '0'..'9' || it in "+-() " }
                val hasDigit = trimmed.any { it in '0'..'9' }
                if (!validChars || !hasDigit) "请输入格式有效的「${component.label}」" else null
            }
        }
    }

    private fun validatePasswordField(
        component: LoginUiComponent.PasswordField,
        chars: CharArray,
        enforceUiRules: Boolean
    ): String? {
        if (chars.any { it == '\u0000' || it.isISOControl() }) {
            return "「${component.label}」包含不支持的控制字符"
        }
        if (chars.size > component.maxLength) {
            return "「${component.label}」长度不能超过 ${component.maxLength} 个字符"
        }
        if (enforceUiRules && component.required && chars.isEmpty()) {
            return "请输入「${component.label}」"
        }
        return null
    }

    private fun validateCodeField(
        component: LoginUiComponent.CodeField,
        chars: CharArray,
        enforceUiRules: Boolean
    ): String? {
        if (chars.any { it == '\u0000' || it.isISOControl() }) {
            return "「${component.label}」包含不支持的控制字符"
        }
        if (chars.isEmpty()) {
            return if (enforceUiRules && component.required) "请输入「${component.label}」" else null
        }
        if (chars.size > component.maxLength) {
            return "「${component.label}」长度不能超过 ${component.maxLength} 位"
        }
        if (enforceUiRules && component.exactLength != null && chars.size != component.exactLength) {
            return "「${component.label}」必须为 ${component.exactLength} 位"
        }
        val charsetOk = when (component.charset) {
            LoginUiCodeCharset.Digits -> chars.all { it in '0'..'9' }
            LoginUiCodeCharset.Alphanumeric -> chars.all {
                it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z'
            }
        }
        if (!charsetOk) {
            return when (component.charset) {
                LoginUiCodeCharset.Digits -> "「${component.label}」仅允许输入数字"
                LoginUiCodeCharset.Alphanumeric -> "「${component.label}」仅允许输入字母或数字"
            }
        }
        return null
    }

    private fun validateCheckbox(
        component: LoginUiComponent.Checkbox,
        chars: CharArray
    ): String? {
        val text = String(chars)
        return if (text == "true" || text == "false") {
            null
        } else {
            "「${component.label}」勾选状态值非法"
        }
    }

    private fun validateSelect(
        component: LoginUiComponent.Select,
        chars: CharArray,
        enforceUiRules: Boolean
    ): String? {
        if (chars.isEmpty()) {
            return if (enforceUiRules && component.required) "请选择「${component.label}」" else null
        }
        val optionId = String(chars)
        return if (component.options.any { it.id == optionId }) {
            null
        } else {
            "「${component.label}」所选选项不在允许范围内"
        }
    }
}

internal object LoginUiDocumentParser {
    private val SafeIdentifier = Regex("[a-zA-Z][a-zA-Z0-9._-]{0,63}")
    private val HtmlTagLikePattern = Regex("<\\s*/?\\s*[a-zA-Z!][^>]*>")
    private val ForbiddenLinkOrSchemePattern = Regex(
        "(?i)(?:\\b(?:https?|javascript|data|intent|file|mailto|tel|vbscript)\\s*://|" +
            "\\b(?:javascript|data|intent|mailto|tel|vbscript)\\s*:|" +
            "\\[[^\\]\\r\\n]{1,120}]\\s*\\([^)\\r\\n]{1,256}\\))"
    )
    private val DocumentAllowedKeys = setOf("revision", "title", "description", "components")
    private val TextAllowedKeys = setOf("type", "id", "text", "variant")
    private val TextFieldAllowedKeys = setOf(
        "type",
        "id",
        "label",
        "placeholder",
        "required",
        "maxLength",
        "inputType"
    )
    private val PasswordFieldAllowedKeys = setOf(
        "type",
        "id",
        "label",
        "placeholder",
        "required",
        "maxLength"
    )
    private val CodeFieldAllowedKeys = setOf(
        "type",
        "id",
        "label",
        "placeholder",
        "required",
        "length",
        "maxLength",
        "charset"
    )
    private val CheckboxAllowedKeys = setOf("type", "id", "label", "defaultChecked")
    private val SelectAllowedKeys = setOf(
        "type",
        "id",
        "label",
        "options",
        "defaultOptionId",
        "required"
    )
    private val SelectOptionAllowedKeys = setOf("id", "label")
    private val ButtonAllowedKeys = setOf("type", "label", "actionId", "submitFields", "variant")
    private val ErrorAllowedKeys = setOf("type", "id", "message", "fieldId")

    fun parse(rawDocument: JSONObject?): LoginUiDocument {
        require(rawDocument != null) { "UI 文档必须是 JSON 对象" }
        val serializedBytes = rawDocument.toString().toByteArray(StandardCharsets.UTF_8)
        require(serializedBytes.size <= LoginUiProtocolLimits.MaxUiDocumentJsonBytes) {
            "UI 文档体积超过 32 KiB 限制"
        }

        val docKeys = rawDocument.keys().asSequence().toSet()
        require(
            "revision" in docKeys &&
                "title" in docKeys &&
                "components" in docKeys &&
                docKeys.all { it in DocumentAllowedKeys }
        ) {
            "UI 文档顶层字段集合非法"
        }

        val revision = parseStrictPositiveRevision(rawDocument.opt("revision"))
        val title = validatePlainSingleLineText(
            value = rawDocument.opt("title"),
            maxLength = LoginUiProtocolLimits.MaxTitleLength,
            fieldLabel = "title"
        )
        val description = if (rawDocument.has("description") && !rawDocument.isNull("description")) {
            validatePlainMultiLineText(
                value = rawDocument.opt("description"),
                maxLength = LoginUiProtocolLimits.MaxDescriptionLength,
                fieldLabel = "description"
            )
        } else {
            null
        }

        val rawComponents = rawDocument.opt("components") as? JSONArray
            ?: throw IllegalArgumentException("components 必须是数组")
        require(rawComponents.length() in 1..LoginUiProtocolLimits.MaxComponents) {
            "components 数量必须在 1..${LoginUiProtocolLimits.MaxComponents} 之间"
        }

        val seenComponentIds = HashSet<String>()
        val seenInputFieldIds = LinkedHashSet<String>()
        val seenButtonActionIds = HashSet<String>()
        val pendingButtons = mutableListOf<Pair<Int, LoginUiComponent.Button>>()
        val pendingErrors = mutableListOf<Pair<Int, LoginUiComponent.ErrorMessage>>()
        var usesExtendedProtocolFeatures = false

        val parsedComponents = List(rawComponents.length()) { index ->
            val item = rawComponents.opt(index) as? JSONObject
                ?: throw IllegalArgumentException("components[$index] 必须是扁平组件对象")
            val type = item.opt("type") as? String
                ?: throw IllegalArgumentException("components[$index].type 必须是字符串")
            when (type) {
                "text" -> {
                    if (item.has("variant")) usesExtendedProtocolFeatures = true
                    parseTextComponent(item, index, seenComponentIds)
                }
                "textField" -> {
                    if (item.has("maxLength") || item.has("inputType")) {
                        usesExtendedProtocolFeatures = true
                    }
                    parseTextFieldComponent(item, index, seenComponentIds, seenInputFieldIds)
                }
                "passwordField" -> {
                    if (item.has("maxLength")) usesExtendedProtocolFeatures = true
                    parsePasswordFieldComponent(item, index, seenComponentIds, seenInputFieldIds)
                }
                "codeField" -> {
                    usesExtendedProtocolFeatures = true
                    parseCodeFieldComponent(item, index, seenComponentIds, seenInputFieldIds)
                }
                "checkbox" -> {
                    usesExtendedProtocolFeatures = true
                    parseCheckboxComponent(item, index, seenComponentIds, seenInputFieldIds)
                }
                "select" -> {
                    usesExtendedProtocolFeatures = true
                    parseSelectComponent(item, index, seenComponentIds, seenInputFieldIds)
                }
                "button" -> {
                    if (item.has("variant")) usesExtendedProtocolFeatures = true
                    parseButtonComponent(item, index, seenButtonActionIds).also { btn ->
                        pendingButtons += index to btn
                    }
                }
                "error" -> {
                    usesExtendedProtocolFeatures = true
                    parseErrorComponent(item, index, seenComponentIds).also { err ->
                        pendingErrors += index to err
                    }
                }
                else -> throw IllegalArgumentException("不支持的声明式登录组件类型：$type")
            }
        }

        require(seenButtonActionIds.isNotEmpty()) {
            "UI 文档至少需要包含一个可交互 button 组件"
        }

        val requiresExplicitButtonSubmitFields = usesExtendedProtocolFeatures ||
            (pendingButtons.size > 1 && seenInputFieldIds.isNotEmpty())

        pendingButtons.forEach { (index, button) ->
            if (requiresExplicitButtonSubmitFields) {
                require(button.submitFieldIds != null) {
                    "components[$index].submitFields 在新协议或多按钮表单中必须显式声明"
                }
            }
            val submitIds = button.submitFieldIds ?: return@forEach
            require(submitIds.all { it in seenInputFieldIds }) {
                "components[$index].submitFields 引用了当前文档不存在的输入字段"
            }
        }

        pendingErrors.forEach { (index, errorItem) ->
            val targetField = errorItem.fieldId ?: return@forEach
            require(targetField in seenInputFieldIds) {
                "components[$index].fieldId 引用了当前文档不存在的输入字段"
            }
        }

        return LoginUiDocument(
            revision = revision,
            title = title,
            description = description,
            components = parsedComponents
        )
    }

    private fun parseTextComponent(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>
    ): LoginUiComponent.Text {
        val keys = item.keys().asSequence().toSet()
        require("text" in keys && keys.all { it in TextAllowedKeys }) {
            "components[$index] text 字段集合非法"
        }
        val optionalId = parseOptionalUniqueComponentId(item, index, seenComponentIds)
        val text = validatePlainMultiLineText(
            value = item.opt("text"),
            maxLength = LoginUiProtocolLimits.MaxTextContentLength,
            fieldLabel = "components[$index].text"
        )
        val variant = if (item.has("variant")) {
            val rawVariant = item.opt("variant") as? String
                ?: throw IllegalArgumentException("components[$index].variant 必须是字符串")
            LoginUiTextVariant.fromWire(rawVariant)
                ?: throw IllegalArgumentException("components[$index].variant 不受支持：$rawVariant")
        } else {
            LoginUiTextVariant.Normal
        }
        return LoginUiComponent.Text(
            id = optionalId,
            text = text,
            variant = variant
        )
    }

    private fun parseTextFieldComponent(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>,
        seenInputFieldIds: MutableSet<String>
    ): LoginUiComponent.TextField {
        val keys = item.keys().asSequence().toSet()
        require("id" in keys && "label" in keys && keys.all { it in TextFieldAllowedKeys }) {
            "components[$index] textField 字段集合非法（禁止预填或未知属性）"
        }
        val id = parseRequiredInputId(item, index, seenComponentIds, seenInputFieldIds)
        val label = validatePlainSingleLineText(
            value = item.opt("label"),
            maxLength = LoginUiProtocolLimits.MaxLabelLength,
            fieldLabel = "components[$index].label"
        )
        val placeholder = parseOptionalPlaceholder(item, index)
        val required = parseOptionalBoolean(item, "required", index, defaultValue = false)
        val maxLength = if (item.has("maxLength")) {
            parseBoundedInt(
                raw = item.opt("maxLength"),
                min = 1,
                max = LoginUiProtocolLimits.MaxFieldMaxLength,
                fieldLabel = "components[$index].maxLength"
            )
        } else {
            LoginUiProtocolLimits.DefaultFieldMaxLength
        }
        val inputType = if (item.has("inputType")) {
            val rawType = item.opt("inputType") as? String
                ?: throw IllegalArgumentException("components[$index].inputType 必须是字符串")
            LoginUiTextInputType.fromWire(rawType)
                ?: throw IllegalArgumentException("components[$index].inputType 不受支持：$rawType")
        } else {
            LoginUiTextInputType.Text
        }
        return LoginUiComponent.TextField(
            id = id,
            label = label,
            placeholder = placeholder,
            required = required,
            maxLength = maxLength,
            inputType = inputType
        )
    }

    private fun parsePasswordFieldComponent(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>,
        seenInputFieldIds: MutableSet<String>
    ): LoginUiComponent.PasswordField {
        val keys = item.keys().asSequence().toSet()
        require("id" in keys && "label" in keys && keys.all { it in PasswordFieldAllowedKeys }) {
            "components[$index] passwordField 字段集合非法（严禁密码预填或未知属性）"
        }
        val id = parseRequiredInputId(item, index, seenComponentIds, seenInputFieldIds)
        val label = validatePlainSingleLineText(
            value = item.opt("label"),
            maxLength = LoginUiProtocolLimits.MaxLabelLength,
            fieldLabel = "components[$index].label"
        )
        val placeholder = parseOptionalPlaceholder(item, index)
        val required = parseOptionalBoolean(item, "required", index, defaultValue = false)
        val maxLength = if (item.has("maxLength")) {
            parseBoundedInt(
                raw = item.opt("maxLength"),
                min = 1,
                max = LoginUiProtocolLimits.MaxFieldMaxLength,
                fieldLabel = "components[$index].maxLength"
            )
        } else {
            LoginUiProtocolLimits.DefaultFieldMaxLength
        }
        return LoginUiComponent.PasswordField(
            id = id,
            label = label,
            placeholder = placeholder,
            required = required,
            maxLength = maxLength
        )
    }

    private fun parseCodeFieldComponent(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>,
        seenInputFieldIds: MutableSet<String>
    ): LoginUiComponent.CodeField {
        val keys = item.keys().asSequence().toSet()
        require("id" in keys && "label" in keys && keys.all { it in CodeFieldAllowedKeys }) {
            "components[$index] codeField 字段集合非法（严禁验证码预填或未知属性）"
        }
        val id = parseRequiredInputId(item, index, seenComponentIds, seenInputFieldIds)
        val label = validatePlainSingleLineText(
            value = item.opt("label"),
            maxLength = LoginUiProtocolLimits.MaxLabelLength,
            fieldLabel = "components[$index].label"
        )
        val placeholder = parseOptionalPlaceholder(item, index)
        val required = parseOptionalBoolean(item, "required", index, defaultValue = false)
        val exactLength = if (item.has("length")) {
            parseBoundedInt(
                raw = item.opt("length"),
                min = LoginUiProtocolLimits.MinCodeLength,
                max = LoginUiProtocolLimits.MaxCodeExactLength,
                fieldLabel = "components[$index].length"
            )
        } else {
            null
        }
        val maxLength = if (item.has("maxLength")) {
            val parsedMax = parseBoundedInt(
                raw = item.opt("maxLength"),
                min = LoginUiProtocolLimits.MinCodeLength,
                max = LoginUiProtocolLimits.MaxCodeMaxLength,
                fieldLabel = "components[$index].maxLength"
            )
            require(exactLength == null || parsedMax == exactLength) {
                "components[$index] 同时指定 length 与 maxLength 时两者必须一致"
            }
            parsedMax
        } else {
            exactLength ?: LoginUiProtocolLimits.DefaultCodeMaxLength
        }
        val charset = if (item.has("charset")) {
            val rawCharset = item.opt("charset") as? String
                ?: throw IllegalArgumentException("components[$index].charset 必须是字符串")
            LoginUiCodeCharset.fromWire(rawCharset)
                ?: throw IllegalArgumentException("components[$index].charset 不受支持：$rawCharset")
        } else {
            LoginUiCodeCharset.Digits
        }
        return LoginUiComponent.CodeField(
            id = id,
            label = label,
            placeholder = placeholder,
            required = required,
            exactLength = exactLength,
            maxLength = maxLength,
            charset = charset
        )
    }

    private fun parseCheckboxComponent(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>,
        seenInputFieldIds: MutableSet<String>
    ): LoginUiComponent.Checkbox {
        val keys = item.keys().asSequence().toSet()
        require("id" in keys && "label" in keys && keys.all { it in CheckboxAllowedKeys }) {
            "components[$index] checkbox 字段集合非法"
        }
        val id = parseRequiredInputId(item, index, seenComponentIds, seenInputFieldIds)
        val label = validatePlainSingleLineText(
            value = item.opt("label"),
            maxLength = LoginUiProtocolLimits.MaxLabelLength,
            fieldLabel = "components[$index].label"
        )
        val defaultChecked = parseOptionalBoolean(item, "defaultChecked", index, defaultValue = false)
        return LoginUiComponent.Checkbox(
            id = id,
            label = label,
            defaultChecked = defaultChecked
        )
    }

    private fun parseSelectComponent(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>,
        seenInputFieldIds: MutableSet<String>
    ): LoginUiComponent.Select {
        val keys = item.keys().asSequence().toSet()
        require(
            "id" in keys &&
                "label" in keys &&
                "options" in keys &&
                keys.all { it in SelectAllowedKeys }
        ) {
            "components[$index] select 字段集合非法"
        }
        val id = parseRequiredInputId(item, index, seenComponentIds, seenInputFieldIds)
        val label = validatePlainSingleLineText(
            value = item.opt("label"),
            maxLength = LoginUiProtocolLimits.MaxLabelLength,
            fieldLabel = "components[$index].label"
        )
        val rawOptions = item.opt("options") as? JSONArray
            ?: throw IllegalArgumentException("components[$index].options 必须是数组")
        require(
            rawOptions.length() in LoginUiProtocolLimits.MinSelectOptions..LoginUiProtocolLimits.MaxSelectOptions
        ) {
            "components[$index].options 数量必须在 ${LoginUiProtocolLimits.MinSelectOptions}..${LoginUiProtocolLimits.MaxSelectOptions} 之间"
        }
        val seenOptionIds = HashSet<String>()
        val options = List(rawOptions.length()) { optIndex ->
            val optObj = rawOptions.opt(optIndex) as? JSONObject
                ?: throw IllegalArgumentException("components[$index].options[$optIndex] 必须是扁平对象")
            val optKeys = optObj.keys().asSequence().toSet()
            require(
                "id" in optKeys &&
                    "label" in optKeys &&
                    optKeys.all { it in SelectOptionAllowedKeys }
            ) {
                "components[$index].options[$optIndex] 字段集合非法"
            }
            val optId = validateIdentifier(
                optObj.opt("id"),
                "components[$index].options[$optIndex].id"
            )
            require(seenOptionIds.add(optId)) {
                "components[$index].options 包含重复 optionId：$optId"
            }
            val optLabel = validatePlainSingleLineText(
                value = optObj.opt("label"),
                maxLength = LoginUiProtocolLimits.MaxSelectOptionLabelLength,
                fieldLabel = "components[$index].options[$optIndex].label"
            )
            LoginUiSelectOption(id = optId, label = optLabel)
        }
        val defaultOptionId = if (item.has("defaultOptionId") && !item.isNull("defaultOptionId")) {
            val rawDefault = validateIdentifier(
                item.opt("defaultOptionId"),
                "components[$index].defaultOptionId"
            )
            require(rawDefault in seenOptionIds) {
                "components[$index].defaultOptionId 不在已声明 options 中"
            }
            rawDefault
        } else {
            null
        }
        val required = parseOptionalBoolean(item, "required", index, defaultValue = false)
        return LoginUiComponent.Select(
            id = id,
            label = label,
            options = options,
            defaultOptionId = defaultOptionId,
            required = required
        )
    }

    private fun parseButtonComponent(
        item: JSONObject,
        index: Int,
        seenButtonActionIds: MutableSet<String>
    ): LoginUiComponent.Button {
        val keys = item.keys().asSequence().toSet()
        require("label" in keys && "actionId" in keys && keys.all { it in ButtonAllowedKeys }) {
            "components[$index] button 字段集合非法"
        }
        val actionId = validateIdentifier(item.opt("actionId"), "components[$index].actionId")
        require(seenButtonActionIds.add(actionId)) {
            "按钮 actionId 重复：$actionId"
        }
        val label = validatePlainSingleLineText(
            value = item.opt("label"),
            maxLength = LoginUiProtocolLimits.MaxButtonLabelLength,
            fieldLabel = "components[$index].label"
        )
        val submitFieldIds = if (item.has("submitFields")) {
            val arr = item.opt("submitFields") as? JSONArray
                ?: throw IllegalArgumentException("components[$index].submitFields 必须是字符串数组")
            require(arr.length() <= LoginUiProtocolLimits.MaxEventFields) {
                "components[$index].submitFields 数量超出上限"
            }
            val ids = linkedSetOf<String>()
            for (i in 0 until arr.length()) {
                val fieldId = validateIdentifier(arr.opt(i), "components[$index].submitFields[$i]")
                require(ids.add(fieldId)) { "submitFields 包含重复字段 ID：$fieldId" }
            }
            ids
        } else {
            null
        }
        val variant = if (item.has("variant")) {
            val rawVariant = item.opt("variant") as? String
                ?: throw IllegalArgumentException("components[$index].variant 必须是字符串")
            LoginUiButtonVariant.fromWire(rawVariant)
                ?: throw IllegalArgumentException("components[$index].variant 不受支持：$rawVariant")
        } else {
            LoginUiButtonVariant.Primary
        }
        return LoginUiComponent.Button(
            actionId = actionId,
            label = label,
            submitFieldIds = submitFieldIds,
            variant = variant
        )
    }

    private fun parseErrorComponent(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>
    ): LoginUiComponent.ErrorMessage {
        val keys = item.keys().asSequence().toSet()
        require("message" in keys && keys.all { it in ErrorAllowedKeys }) {
            "components[$index] error 字段集合非法"
        }
        val optionalId = parseOptionalUniqueComponentId(item, index, seenComponentIds)
        val message = validatePlainMultiLineText(
            value = item.opt("message"),
            maxLength = LoginUiProtocolLimits.MaxErrorMessageLength,
            fieldLabel = "components[$index].message"
        )
        val fieldId = if (item.has("fieldId") && !item.isNull("fieldId")) {
            validateIdentifier(item.opt("fieldId"), "components[$index].fieldId")
        } else {
            null
        }
        return LoginUiComponent.ErrorMessage(
            id = optionalId,
            message = message,
            fieldId = fieldId
        )
    }

    private fun parseOptionalUniqueComponentId(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>
    ): String? = if (item.has("id") && !item.isNull("id")) {
        val id = validateIdentifier(item.opt("id"), "components[$index].id")
        require(seenComponentIds.add(id)) { "组件 ID 重复：$id" }
        id
    } else {
        null
    }

    private fun parseRequiredInputId(
        item: JSONObject,
        index: Int,
        seenComponentIds: MutableSet<String>,
        seenInputFieldIds: MutableSet<String>
    ): String {
        val id = validateIdentifier(item.opt("id"), "components[$index].id")
        require(seenComponentIds.add(id) && seenInputFieldIds.add(id)) {
            "输入组件 ID 重复：$id"
        }
        return id
    }

    private fun parseOptionalPlaceholder(item: JSONObject, index: Int): String? =
        if (item.has("placeholder") && !item.isNull("placeholder")) {
            validatePlainSingleLineText(
                value = item.opt("placeholder"),
                maxLength = LoginUiProtocolLimits.MaxPlaceholderLength,
                fieldLabel = "components[$index].placeholder"
            )
        } else {
            null
        }

    private fun parseOptionalBoolean(
        item: JSONObject,
        key: String,
        index: Int,
        defaultValue: Boolean
    ): Boolean = if (item.has(key)) {
        val raw = item.opt(key)
        require(raw is Boolean) { "components[$index].$key 必须是布尔值" }
        raw
    } else {
        defaultValue
    }

    private fun parseBoundedInt(
        raw: Any?,
        min: Int,
        max: Int,
        fieldLabel: String
    ): Int {
        val value = when (raw) {
            is Int -> raw
            is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            else -> null
        } ?: throw IllegalArgumentException("$fieldLabel 必须是整数")
        require(value in min..max) {
            "$fieldLabel 必须在 $min..$max 之间"
        }
        return value
    }

    private fun parseStrictPositiveRevision(raw: Any?): Int =
        parseBoundedInt(
            raw = raw,
            min = 1,
            max = LoginUiProtocolLimits.MaxUiRevision,
            fieldLabel = "revision"
        )

    internal fun validateIdentifier(raw: Any?, fieldLabel: String): String {
        val text = raw as? String ?: throw IllegalArgumentException("$fieldLabel 必须是字符串")
        require(
            text.length <= LoginUiProtocolLimits.MaxComponentIdLength &&
                SafeIdentifier.matches(text) &&
                text.none(Char::isISOControl)
        ) {
            "$fieldLabel 标识符非法"
        }
        return text
    }

    private fun validatePlainSingleLineText(value: Any?, maxLength: Int, fieldLabel: String): String {
        val text = value as? String ?: throw IllegalArgumentException("$fieldLabel 必须是字符串")
        val trimmed = text.trim()
        require(
            trimmed.isNotEmpty() &&
                trimmed == text &&
                text.length <= maxLength &&
                text.none(Char::isISOControl) &&
                !HtmlTagLikePattern.containsMatchIn(text) &&
                !ForbiddenLinkOrSchemePattern.containsMatchIn(text)
        ) {
            "$fieldLabel 为空、超长、包含控制字符或包含禁止的 HTML / 外部链接"
        }
        return text
    }

    private fun validatePlainMultiLineText(value: Any?, maxLength: Int, fieldLabel: String): String {
        val text = value as? String ?: throw IllegalArgumentException("$fieldLabel 必须是字符串")
        val trimmed = text.trim()
        require(
            trimmed.isNotEmpty() &&
                trimmed == text &&
                text.length <= maxLength &&
                text.none { it.isISOControl() && it != '\n' } &&
                !HtmlTagLikePattern.containsMatchIn(text) &&
                !ForbiddenLinkOrSchemePattern.containsMatchIn(text)
        ) {
            "$fieldLabel 为空、超长、包含非法控制字符或包含禁止的 HTML / 外部链接"
        }
        return text
    }
}
