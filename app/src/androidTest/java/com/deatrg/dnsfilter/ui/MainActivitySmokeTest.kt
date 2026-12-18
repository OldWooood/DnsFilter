package com.deatrg.dnsfilter.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.deatrg.dnsfilter.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 设备 Compose 冒烟测试：单页 + 锚点芯片导航，不启动 VPN 或改写配置。 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun chipsNavigateToSectionsAndAddServerDialogOpens() {
        composeRule.onNodeWithText(string(R.string.app_name)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.action_start)).assertIsDisplayed()

        // 点击 DNS 锚点芯片，动画滚动到 DNS 分区
        composeRule.onNodeWithText(string(R.string.nav_dns)).performClick()
        composeRule.onNodeWithText(string(R.string.dns_servers_title)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(string(R.string.dns_server_add)).performClick()
        composeRule.onNodeWithText(string(R.string.dns_server_name)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.dns_server_address)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.action_cancel)).performClick()

        // 点击 Filters 锚点芯片，滚动到过滤分区
        composeRule.onNodeWithText(string(R.string.nav_filters)).performClick()
        composeRule.onNodeWithText(string(R.string.filter_lists_title)).assertIsDisplayed()
    }

    private fun string(resourceId: Int): String = composeRule.activity.getString(resourceId)
}
