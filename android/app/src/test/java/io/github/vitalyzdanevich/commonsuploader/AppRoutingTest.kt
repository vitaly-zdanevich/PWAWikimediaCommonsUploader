package io.github.vitalyzdanevich.commonsuploader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRoutingTest {
	@Test
	fun shouldStayInWebViewAllowsAppAndOAuthHostsOnly() {
		assertTrue(
			AppRouting.shouldStayInWebView(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/",
			),
		)
		assertTrue(
			AppRouting.shouldStayInWebView(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader",
			),
		)
		assertTrue(AppRouting.shouldStayInWebView("meta.wikimedia.org", "/w/rest.php/oauth2/authorize"))
		assertTrue(AppRouting.shouldStayInWebView("login.wikimedia.org", "/wiki/Special:UserLogin"))
		assertTrue(AppRouting.shouldStayInWebView("auth.wikimedia.org", "/commonswiki/wiki/Special:UserLogin"))

		assertFalse(
			AppRouting.shouldStayInWebView(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploaderEvil/",
			),
		)
		assertFalse(AppRouting.shouldStayInWebView("commons.wikimedia.org", "/wiki/File:Batumi.jpg"))
		assertFalse(AppRouting.shouldStayInWebView("github.com", "/vitaly-zdanevich"))
		assertFalse(AppRouting.shouldStayInWebView(null, "/PWAWikimediaCommonsUploader/"))
	}

	@Test
	fun resolveLocalAssetPathMapsAppRoutesAndBlocksTraversal() {
		assertEquals(
			"www/index.html",
			AppRouting.resolveLocalAssetPath(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/",
			),
		)
		assertEquals(
			"www/index.html",
			AppRouting.resolveLocalAssetPath(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader",
			),
		)
		assertEquals(
			"www/assets/index-abc.js",
			AppRouting.resolveLocalAssetPath(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/assets/index-abc.js",
			),
		)
		assertTrue(
			AppRouting.isAppAssetUrl(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/../secret",
			),
		)
		assertNull(
			AppRouting.resolveLocalAssetPath(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/../secret",
			),
		)
		assertNull(
			AppRouting.resolveLocalAssetPath(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/__android_shared__/tok-1",
			),
		)
		assertFalse(
			AppRouting.isAppAssetUrl(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/__android_shared__/tok-1",
			),
		)
		assertNull(AppRouting.resolveLocalAssetPath("commons.wikimedia.org", "/w/api.php"))
	}

	@Test
	fun mimeTypeForAssetMatchesBundledWebTypes() {
		assertEquals("text/html", AppRouting.mimeTypeForAsset("www/index.html"))
		assertEquals("application/javascript", AppRouting.mimeTypeForAsset("www/assets/index.js"))
		assertEquals("text/css", AppRouting.mimeTypeForAsset("www/assets/index.css"))
		assertEquals("application/manifest+json", AppRouting.mimeTypeForAsset("www/manifest.webmanifest"))
		assertEquals("image/png", AppRouting.mimeTypeForAsset("www/icons/icon-192.png"))
		assertEquals("image/svg+xml", AppRouting.mimeTypeForAsset("www/icons/icon.svg"))
		assertEquals("video/mp4", AppRouting.mimeTypeForAsset("www/keepawake.mp4"))
		assertEquals("application/octet-stream", AppRouting.mimeTypeForAsset("www/unknown.xyz"))
	}

	@Test
	fun extractSharedTokenParsesValidTokensAndRejectsTraversal() {
		assertEquals(
			"abc-123",
			AppRouting.extractSharedToken(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/__android_shared__/abc-123",
			),
		)
		assertEquals(
			"abc-123",
			AppRouting.extractSharedToken(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/__android_shared__/abc-123/",
			),
		)
		assertNull(
			AppRouting.extractSharedToken(
				"evil.example",
				"/PWAWikimediaCommonsUploader/__android_shared__/abc-123",
			),
		)
		assertNull(
			AppRouting.extractSharedToken(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/__android_shared__/",
			),
		)
		assertNull(
			AppRouting.extractSharedToken(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/__android_shared__/../secret",
			),
		)
		assertNull(
			AppRouting.extractSharedToken(
				"vitaly-zdanevich.github.io",
				"/PWAWikimediaCommonsUploader/__android_shared__/a/b",
			),
		)
	}

	@Test
	fun isAllowedGeolocationOriginRequiresExactHttpsAppHost() {
		assertTrue(AppRouting.isAllowedGeolocationOrigin("https://vitaly-zdanevich.github.io"))
		assertTrue(AppRouting.isAllowedGeolocationOrigin("https://vitaly-zdanevich.github.io/"))
		assertFalse(AppRouting.isAllowedGeolocationOrigin("http://vitaly-zdanevich.github.io"))
		assertFalse(AppRouting.isAllowedGeolocationOrigin("https://vitaly-zdanevich.github.io.evil.com"))
		assertFalse(AppRouting.isAllowedGeolocationOrigin("not a uri"))
		assertFalse(AppRouting.isAllowedGeolocationOrigin(null))
	}

	@Test
	fun defaultSharedNameNormalizesCommonMimeExtensions() {
		assertEquals("Shared_1000.jpg", AppRouting.defaultSharedName("image/jpeg", 1000L))
		assertEquals("Shared_1000.mov", AppRouting.defaultSharedName("video/quicktime", 1000L))
		assertEquals("Shared_1000.webp", AppRouting.defaultSharedName("image/webp; charset=binary", 1000L))
		assertEquals("Shared_1000.bin", AppRouting.defaultSharedName("application", 1000L))
	}

	@Test
	fun shouldUseVideoCaptureDistinguishesVideoFromImage() {
		assertTrue(AppRouting.shouldUseVideoCapture(listOf("video/*")))
		assertTrue(AppRouting.shouldUseVideoCapture(listOf("image/*", "video/mp4")))
		assertFalse(AppRouting.shouldUseVideoCapture(listOf("image/*")))
		assertFalse(AppRouting.shouldUseVideoCapture(emptyList()))
	}

	@Test
	fun serializeSharedMetaEscapesJsonStrings() {
		assertEquals("[]", AppRouting.serializeSharedMeta(emptyList()))
		val json = AppRouting.serializeSharedMeta(
			listOf(
				SharedMeta("t1", "Batumi \"sunset\"\\1.jpg", "image/jpeg", 42L),
				SharedMeta("t2", "clip\n2.mov", "video/quicktime", 99L),
			),
		)
		assertEquals(
			"[{\"token\":\"t1\",\"name\":\"Batumi \\\"sunset\\\"\\\\1.jpg\"," +
				"\"type\":\"image/jpeg\",\"lastModified\":42}," +
				"{\"token\":\"t2\",\"name\":\"clip\\n2.mov\"," +
				"\"type\":\"video/quicktime\",\"lastModified\":99}]",
			json,
		)
	}
}
