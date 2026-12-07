package org.example.fireflyvpn.ui.navigation

object AppRoute {
    const val MAIN = "main"
    const val PER_APP_PROXY = "per_app_proxy"
    const val NODE_LIST = "node_list"
    const val NETWORK_TOOLBOX = "network_toolbox"
    const val UNLOCK_TEST = "unlock_test"
    const val UNLOCK_TEST_RESULT = "unlock_test_result"
    const val UNLOCK_TEST_DETAIL_NODE_ARGUMENT = "nodeId"
    const val UNLOCK_TEST_DETAIL_IP_VERSION_ARGUMENT = "ipVersion"
    const val UNLOCK_TEST_DETAIL =
        "unlock_test_detail/{$UNLOCK_TEST_DETAIL_NODE_ARGUMENT}/{$UNLOCK_TEST_DETAIL_IP_VERSION_ARGUMENT}"
    const val AUTO_TEST_RESULT = "auto_test_result"
    const val AUTO_TEST_DETAIL_ARGUMENT = "nodeId"
    const val AUTO_TEST_DETAIL = "auto_test_detail/{$AUTO_TEST_DETAIL_ARGUMENT}"
    const val OTHER_CONFIG = "other_config"
    const val LAN_PROXY = "lan_proxy"
    const val QR_IMPORT_GROUP_ARGUMENT = "importGroupId"
    const val QR_SCANNER = "qr_scanner/{$QR_IMPORT_GROUP_ARGUMENT}"
    const val RUNTIME_LOG = "runtime_log"
    const val SUBSCRIPTION_MANAGEMENT = "subscription_management"
    const val SUBSCRIPTION_GROUP_ADD = "subscription_group_add"
    const val SUBSCRIPTION_GROUP_EDIT_ARGUMENT = "groupId"
    const val SUBSCRIPTION_GROUP_EDIT = "subscription_group_edit/{$SUBSCRIPTION_GROUP_EDIT_ARGUMENT}"
    const val RULE_MANAGEMENT = "rule_management"
    const val RULE_DETAIL_ARGUMENT = "ruleId"
    const val RULE_DETAIL = "rule_detail/{$RULE_DETAIL_ARGUMENT}"

    fun ruleDetail(ruleId: String): String = "rule_detail/$ruleId"
    fun editSubscriptionGroup(groupId: String): String = "subscription_group_edit/$groupId"
    fun scanQrCode(groupId: String): String = "qr_scanner/$groupId"
    fun autoTestDetail(nodeId: String): String = "auto_test_detail/$nodeId"
    fun unlockTestDetail(nodeId: String, ipVersion: String): String =
        "unlock_test_detail/$nodeId/$ipVersion"
}
