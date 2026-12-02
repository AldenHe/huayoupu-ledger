package net.ankio.ledger

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.ankio.ledger.ui.shareUris
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareIntentTest {
    private val image = Uri.parse("content://synthetic.images/bill/1")
    private fun share(action:String=Intent.ACTION_SEND) = Intent(action).setType("image/png")

    @Test fun acceptsImageStreamsAndDeduplicatesMultipleImages() {
        assertEquals(listOf(image),shareUris(share().putExtra(Intent.EXTRA_STREAM,image)))
        val second=Uri.parse("content://synthetic.images/bill/2")
        val multiple=share(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM,arrayListOf(image,image,second))
        assertEquals(listOf(image,second),shareUris(multiple))
    }

    @Test fun clipFallbackStillRequiresImageShareActionAndContentUri() {
        val clip=ClipData.newRawUri("合成图片",image)
        assertEquals(listOf(image),shareUris(share().apply { clipData=clip }))
        assertTrue(shareUris(Intent(Intent.ACTION_VIEW).setType("image/png").apply { clipData=clip }).isEmpty())
        assertTrue(shareUris(share().setType("text/plain").apply { clipData=clip }).isEmpty())
        assertTrue(shareUris(share().apply { type=null;clipData=clip }).isEmpty())
        for(uri in listOf("file:///data/local/private.png","https://synthetic.invalid/image","content:/image")) {
            assertTrue(shareUris(share().putExtra(Intent.EXTRA_STREAM,Uri.parse(uri))).isEmpty())
        }
    }

    @Test fun missingOrMalformedExtrasFailSafely() {
        assertTrue(shareUris(share()).isEmpty())
        assertTrue(shareUris(share().putExtra(Intent.EXTRA_STREAM,"不是图片 URI")).isEmpty())
        val clip=ClipData.newRawUri("合成图片",image)
        assertTrue(shareUris(share().putExtra(Intent.EXTRA_STREAM,Bundle()).apply { clipData=clip }).isEmpty())
        val badList=share(Intent.ACTION_SEND_MULTIPLE)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM,arrayListOf<android.os.Parcelable>(image,Bundle()))
            .apply { clipData=clip }
        assertTrue(shareUris(badList).isEmpty())
    }
}
