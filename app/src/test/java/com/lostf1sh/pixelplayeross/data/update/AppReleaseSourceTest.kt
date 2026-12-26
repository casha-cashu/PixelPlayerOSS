package com.lostf1sh.pixelplayeross.data.update

import com.google.common.truth.Truth.assertThat
import org.json.JSONArray
import org.junit.jupiter.api.Test

class AppReleaseSourceTest {

    @Test
    fun `newest stable is picked by semver even when listed later`() {
        val releases = JSONArray(
            listOf(
                release("v0.9.0", prerelease = false),
                release("v1.0.2", prerelease = false),
                release("v1.0.1", prerelease = false),
            ).joinToString(prefix = "[", postfix = "]")
        )

        val latest = AppReleaseSource.parseLatestStable(releases, listOf("arm64-v8a"))!!

        assertThat(latest.channel).isEqualTo(UpdateChannel.STABLE)
        assertThat(latest.versionName).isEqualTo("1.0.2")
        assertThat(latest.versionCode).isNull()
        assertThat(latest.apkUrl).endsWith("/PixelPlayerExtended-1.0.2-arm64-v8a.apk")
    }

    @Test
    fun `stable lookup ignores prereleases, drafts, and incompatible ABIs`() {
        val releases = JSONArray(
            listOf(
                release("v2.0.0", prerelease = false, draft = true),
                release("v1.5.0-alpha.1", prerelease = true),
                release("v1.4.0", prerelease = false, abis = listOf("x86_64")),
                release("v1.2.0", prerelease = false),
            ).joinToString(prefix = "[", postfix = "]")
        )

        assertThat(AppReleaseSource.parseLatestStable(releases, listOf("arm64-v8a"))!!.versionName)
            .isEqualTo("1.2.0")
        assertThat(AppReleaseSource.parseLatestStable(releases, listOf("x86"))).isNull()
    }

    @Test
    fun `stable asset also matches default gradle release naming`() {
        val releases = JSONArray(
            """[{"tag_name":"v1.0.0","prerelease":false,"draft":false,
                 "html_url":"https://github.com/casha-cashu/PixelPlayerExtended/releases/tag/v1.0.0",
                 "assets":[{"name":"app-arm64-v8a-release.apk","size":60000000,
                   "browser_download_url":"https://github.com/casha-cashu/PixelPlayerExtended/releases/download/v1.0.0/app-arm64-v8a-release.apk"}]}]"""
        )

        val latest = AppReleaseSource.parseLatestStable(releases, listOf("arm64-v8a"))!!

        assertThat(latest.apkUrl).endsWith("/app-arm64-v8a-release.apk")
    }

    @Test
    fun `stable versions compare numerically and upgrade prereleases`() {
        val v100 = stableRelease("1.0.0")
        val v1010 = stableRelease("1.0.10")
        val v102 = stableRelease("1.0.2")

        assertThat(v1010.isNewerThan("1.0.2", installedVersionCode = 1)).isTrue()
        assertThat(v102.isNewerThan("1.0.10", installedVersionCode = 1)).isFalse()
        assertThat(v100.isNewerThan("1.0.0", installedVersionCode = 1)).isFalse()
        assertThat(v100.isNewerThan("1.0.0-alpha.5", installedVersionCode = 1)).isTrue()
        assertThat(v100.isNewerThan("2.0.0-alpha.1", installedVersionCode = 1)).isFalse()
        assertThat(v100.isNewerThan("0.9.9-alpha.9", installedVersionCode = 1)).isTrue()
    }

    @Test
    fun `newest alpha is picked by version even when the API lists it later`() {
        val releases = JSONArray(
            listOf(
                release("v0.3.0-alpha.9"),
                release("v0.3.0-alpha.16"),
                release("v0.3.0-alpha.15"),
            ).joinToString(prefix = "[", postfix = "]")
        )

        val latest = AppReleaseSource.parseLatestAlpha(releases, listOf("arm64-v8a"))!!

        assertThat(latest.versionName).isEqualTo("0.3.0-alpha.16")
        assertThat(latest.apkUrl).endsWith("/PixelPlayerExtended-0.3.0-alpha.16-arm64-v8a.apk")
    }

    @Test
    fun `alpha asset follows the device ABI preference order`() {
        val releases = JSONArray("[${release("v0.3.0-alpha.16")}]")

        val latest = AppReleaseSource.parseLatestAlpha(releases, listOf("armeabi-v7a", "arm64-v8a"))!!

        assertThat(latest.apkUrl).endsWith("-armeabi-v7a.apk")
    }

    @Test
    fun `drafts, stable tags and releases without a matching APK are not offered as alpha`() {
        val releases = JSONArray(
            listOf(
                release("v0.3.0-alpha.20", draft = true),
                release("v0.4.0", prerelease = false),
                release("v0.3.0-alpha.19", abis = listOf("x86_64")),
                release("v0.3.0-alpha.18"),
            ).joinToString(prefix = "[", postfix = "]")
        )

        assertThat(AppReleaseSource.parseLatestAlpha(releases, listOf("arm64-v8a"))!!.versionName)
            .isEqualTo("0.3.0-alpha.18")
        assertThat(AppReleaseSource.parseLatestAlpha(releases, listOf("x86"))).isNull()
    }

    @Test
    fun `alpha versions order by base version before build number`() {
        val olderBaseHigherBuild = alphaRelease("0.3.0-alpha.99")
        val newerBase = alphaRelease("0.4.0-alpha.1")

        assertThat(newerBase.isNewerThan("0.3.0-alpha.99", installedVersionCode = 300099)).isTrue()
        assertThat(olderBaseHigherBuild.isNewerThan("0.4.0-alpha.1", installedVersionCode = 400001)).isFalse()
        assertThat(alphaRelease("0.3.0-alpha.16").isNewerThan("0.3.0-alpha.16", 300016)).isFalse()
    }

    @Test
    fun `PR builds on the alpha key are offered any published alpha`() {
        assertThat(alphaRelease("0.3.0-alpha.16").isNewerThan("0.3.0-pr.137.ba94188", 3)).isTrue()
    }

    @Test
    fun `installed channel follows the version name published by each pipeline`() {
        assertThat(UpdateChannel.ofVersionName("1.0.0")).isEqualTo(UpdateChannel.STABLE)
        assertThat(UpdateChannel.ofVersionName("0.3.0-alpha.16")).isEqualTo(UpdateChannel.ALPHA)
        assertThat(UpdateChannel.ofVersionName("0.3.0-pr.137.ba94188")).isEqualTo(UpdateChannel.ALPHA)
    }

    private fun stableRelease(versionName: String) = AppRelease(
        channel = UpdateChannel.STABLE,
        versionName = versionName,
        versionCode = null,
        apkUrl = "https://example.invalid/app.apk",
        apkSizeBytes = null,
        pageUrl = "https://example.invalid",
    )

    private fun alphaRelease(versionName: String) = AppRelease(
        channel = UpdateChannel.ALPHA,
        versionName = versionName,
        versionCode = null,
        apkUrl = "https://example.invalid/app.apk",
        apkSizeBytes = null,
        pageUrl = "https://example.invalid",
    )

    private fun release(
        tag: String,
        prerelease: Boolean = true,
        draft: Boolean = false,
        abis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
    ): String {
        val name = tag.removePrefix("v")
        val assets = abis.joinToString(prefix = "[", postfix = "]") { abi ->
            """{"name":"PixelPlayerExtended-$name-$abi.apk","size":60000000,
               "browser_download_url":"https://github.com/casha-cashu/PixelPlayerExtended/releases/download/$tag/PixelPlayerExtended-$name-$abi.apk"}"""
        }
        return """{"tag_name":"$tag","prerelease":$prerelease,"draft":$draft,
                   "html_url":"https://github.com/casha-cashu/PixelPlayerExtended/releases/tag/$tag","assets":$assets}"""
    }
}
