@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.cratesync

import com.cratesync.drive.GoogleDriveApiClient
import com.cratesync.platform.createPlatformHttpClient
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

@JsFun("""() => ({
    user: {uid: 'fixture-uid', email: 'tester@example.test', displayName: 'Test account',
           getIdToken: () => Promise.resolve('fixture-firebase-id')},
    _tokenResponse: {providerId: 'google.com', oauthAccessToken: 'fixture-google-access'}
})""")
private external fun googlePopupResult(): FirebaseUserCredential

@JsFun("""() => {
    const previous = globalThis.fetch;
    globalThis.fetch = async (input, options) => {
        const request = new Request(input, options);
        const url = new URL(request.url);
        if (url.href === 'https://oauth2.googleapis.com/tokeninfo' &&
            request.method === 'POST' && (await request.text()) === 'access_token=fixture-google-access') {
            return Response.json({scope: 'https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/drive.file'});
        }
        if (url.origin === 'https://www.googleapis.com' && url.pathname === '/drive/v3/files' &&
            request.method === 'GET' && request.headers.get('Authorization') === 'Bearer fixture-google-access') {
            return Response.json({files: [{id: 'folder-1', name: 'Test crate', parents: ['root']}]});
        }
        throw new Error('Unexpected request in Google callback test');
    };
    return previous;
}""")
private external fun installGoogleFixture(): JsAny

@JsFun("(previous) => { globalThis.fetch = previous; }")
private external fun restoreFetch(previous: JsAny)

class WasmGoogleCallbackTest {
    @Test
    fun successfulPopupPublishesProfileAndAuthorizesDriveListing() = runTest {
        val previous = installGoogleFixture()
        val http = createPlatformHttpClient()
        try {
            val auth = WasmFirebaseAuth()
            val profile = auth.finishGoogleSignIn(googlePopupResult(), requestDrive = true, requestYouTube = false)
            assertEquals("fixture-uid", profile.uid)
            assertEquals(profile, auth.user.value)
            assertTrue(profile.hasDriveScope)
            assertFalse(profile.hasYouTubeScope)
            assertEquals("fixture-firebase-id", auth.getFirebaseIdToken())
            val drive = GoogleDriveApiClient(http, auth::getDriveAccessToken)
            assertEquals(listOf("Test crate"), drive.listFolders().map { it.name })
            auth.signOut()
            assertNull(auth.user.value)
            assertNull(auth.getDriveAccessToken())
        } finally {
            restoreFetch(previous)
            http.close()
        }
    }
}
