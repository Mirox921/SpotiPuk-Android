package com.project.puk.player

import org.junit.Assert.*
import org.junit.Test

class SpotifyArtworkTest {
    @Test fun playlistWebpIsAcceptedWithoutMislabelingItAsPngInMp3Tags() {
        for(mime in listOf("image/jpeg","image/png")) {
            assertTrue(SpotiPukLocalDl.artworkMimeAllowed(mime,true));assertTrue(SpotiPukLocalDl.artworkMimeAllowed(mime,false))
        }
        assertTrue(SpotiPukLocalDl.artworkMimeAllowed("image/webp",false))
        assertFalse(SpotiPukLocalDl.artworkMimeAllowed("image/webp",true))
        for(mime in listOf("image/svg+xml","text/html","image/gif",null)) assertFalse(SpotiPukLocalDl.artworkMimeAllowed(mime,false))
    }
    @Test fun playlistMosaicsAndAlbumCoversUseOnlyPublicHttpsCdnHosts() {
        for(host in listOf("i.scdn.co","mosaic.scdn.co","image-cdn-ak.spotifycdn.com","image-cdn-fa.spotifycdn.com"))
            assertNotNull(SpotiPukLocalDl.artworkUrl("https://$host/image/cover"))
        for(url in listOf("http://i.scdn.co/image","https://i.scdn.co:444/image","https://user:secret@i.scdn.co/image", "https://i.scdn.co.evil.example/image","https://127.0.0.1/image","file:///data/private"))
            assertNull(url,SpotiPukLocalDl.artworkUrl(url))
    }
}
