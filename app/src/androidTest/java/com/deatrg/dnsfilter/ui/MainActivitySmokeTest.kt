package com.deatrg.dnsfilter.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.deatrg.dnsfilter.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 设备 Compose 冒烟测试：只导航和打开/关闭对话框，不启动 VPN 或改写配置。 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun threeTabsNavigateAndAddServerDialogOpens() {
        val dashboardTab = string(R.string.nav_dashboard)
        val dnsTab = string(R.string.nav_dns)
        val filtersTab = string(R.string.nav_filters)

        composeRule.onAllNodesWithText(dashboardTab).assertCountEquals(2)
        // 图标为装饰性语义，不能和可见导航标签重复朗读。
        composeRule.onAllNodesWithContentDescription(dashboardTab).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(dnsTab).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(filtersTab).assertCountEquals(0)

        composeRule.onNodeWithText(dnsTab).performClick()
        composeRule.onNodeWithText(string(R.string.dns_servers_title)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.dns_server_add)).performClick()
        composeRule.onNodeWithText(string(R.string.dns_server_name)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.dns_server_address)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.action_cancel)).performClick()

        composeRule.onNodeWithText(filtersTab).performClick()
        composeRule.onNodeWithText(string(R.string.filter_lists_title)).assertIsDisplayed()

        composeRule.onNodeWithText(dashboardTab).performClick()
        composeRule.onAllNodesWithText(dashboardTab).assertCountEquals(2)
    }

    private fun string(resourceId: Int): String = composeRule.activity.getString(resourceId)
}
