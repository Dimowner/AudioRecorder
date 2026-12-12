package com.dimowner.audiorecorder.v2.data

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.net.Uri
import io.mockk.every
import io.mockk.mockk

/**
 * Gives this mock resolver a provider client that passes each query to the resolver's own `query`
 * stubs, so a test says what the provider answers in one place. [RecordDocuments] asks a folder
 * through such a client, see `askFolder`.
 *
 * @return the client, for a test that makes it fail on its own.
 */
internal fun ContentResolver.answerThroughProviderClient(): ContentProviderClient {
    val resolver = this
    val client = mockk<ContentProviderClient>(relaxUnitFun = true) {
        every { query(any(), any(), any(), any(), any()) } answers {
            resolver.query(arg(0), arg(1), arg<String?>(2), arg(3), arg<String?>(4))
        }
    }
    every { acquireUnstableContentProviderClient(any<Uri>()) } returns client
    return client
}
