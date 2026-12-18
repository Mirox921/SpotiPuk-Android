package com.project.puk.player

import com.project.puk.core.Lang
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DownloadDiagnosticsTest {
    @Test fun reportAllowsOnlyTypedStateAndDiscardsArbitraryStoredPayloads() {
        val s=DownloadDiagnostics.Snapshot(19,35,"uk","wifi",false,false,8,40000000,1000000000,1024,1,mapOf(Lang.Key.CACHE_VIDEO_RESTRICTED to 1))
        val text=DownloadDiagnostics.render(s,"""[{"minute":1,"event":"SOURCE_FAILURE","code":"VIDEO_RESTRICTED","token":"secret","url":"https://private.test","title":"personal song"},{"event":"secret account","code":"token-secret"},{"event":"UPDATE_REJECTED","code":"cookie-secret"}]""")
        for (secret in listOf("secret","private.test","personal song","account","cookie")) assertFalse(text,text.contains(secret))
        val j=JSONObject(text);assertEquals("uk",j.getString("language"));assertEquals(2,j.getJSONArray("events").length())
        assertEquals("VIDEO_RESTRICTED",j.getJSONArray("events").getJSONObject(0).getString("code"))
        assertEquals(1,j.getJSONObject("queue").getJSONObject("failures").getInt("CACHE_VIDEO_RESTRICTED"))
        assertEquals("unknown",JSONObject(DownloadDiagnostics.render(s.copy(language="personal",network="https://private.test"),"broken")).getString("network"))
    }
    @Test fun eventHistoryIsBounded() {
        val s=DownloadDiagnostics.Snapshot(19,35,"uk","offline",true,false,8,40,100,1024,0,emptyMap())
        val history=(1..100).joinToString(",","[","]") {"""{"minute":$it,"event":"WORK_STARTED"}"""}
        val a=JSONObject(DownloadDiagnostics.render(s,history)).getJSONArray("events")
        assertEquals(40,a.length());assertEquals(61,a.getJSONObject(0).getInt("minute"))
    }
}
