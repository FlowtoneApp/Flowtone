package ink.tenqui.flowtone.app

internal enum class SecondaryPage(val title: String) {
    Settings("\u8bbe\u7f6e"),
    About("\u5173\u4e8e"),
    Updates("检查更新"),
    LocalLibrary("\u672c\u5730\u66f2\u5e93"),
    Playlist("\u6b4c\u5355"),
    Album("\u4e13\u8f91"),
    Artist("\u827a\u672f\u5bb6"),
    ListeningRecords("听歌记录"),
    CredentialSources("凭据与登录"),
    CredentialPlatformLogin("登录方式"),
    CredentialLoginExecution("登录"),
    CredentialAccountDetail("账户详情"),
    CredentialSourceEdit("高级管理"),
    ExtensionSettings("扩展"),
    ExtensionConfiguration("扩展配置"),
    ExtensionInstall("安装扩展"),
    ExtensionNetworkAccess("网络访问"),
    ExtensionCredentialGrants("凭据授权"),
    ExtensionCredentialSourcePicker("选择凭据"),
    OpenSource("\u5f00\u6e90\u7ec4\u4ef6")
}
