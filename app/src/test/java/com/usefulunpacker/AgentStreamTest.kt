package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AgentStreamTest {
    @Test fun escapedSurrogateChunksAreJoinedButMalformedFinalTextAndToolDataAreRejected() {
        fun literal(value:String)="""{"choices":[{"index":0,"delta":{"content":"$value"},"finish_reason":null}]}"""
        val good=read(events(literal("\\ud83d"),literal("\\ude42"),chunk(end="stop"),"[DONE]"))
        assertEquals("🙂",good.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))
        for(value in listOf("\\ud83d","\\ude42","\\ud83dx")) {
            assertEquals("STREAM_INVALID_UTF16",assertThrows(AgentClientException::class.java) {read(events(literal(value),chunk(end="stop"),"[DONE]"))}.message)
        }
        for(value in listOf("hello","🙂","\uD83D","\uDE42","\uD83Dx")) {
            assertEquals(Charsets.UTF_8.newEncoder().canEncode(value),validAgentUnicode(JSONObject().put("path",value)))
        }
        assertFalse(validAgentUnicode(JSONObject().put("\uD83D","value")))
        var nested=JSONObject()
        repeat(70) {nested=JSONObject().put("nested",nested)}
        assertFalse(validAgentUnicode(nested))
    }
    @Test fun publishedChatChunkLayoutIsAcceptedWithoutTheFixtureBuilder() {
        // Literal wire layout adapted from the official Chat Completions streaming-events reference.
        val wire="""
            data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}]}

            data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"Hello"},"finish_reason":null}]}

            data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"choices":[],"usage":{"prompt_tokens":9,"completion_tokens":1}}

            data: [DONE]

        """.trimIndent()+"\n"
        val result=read(wire)
        assertEquals("Hello",result.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))
        assertEquals(9,result.getJSONObject("usage").getInt("prompt_tokens"))
    }
    private fun chunk(delta: JSONObject = JSONObject(), end: String? = null) = JSONObject().put("choices",JSONArray().put(
        JSONObject().put("index",0).put("delta",delta).put("finish_reason",end ?: JSONObject.NULL))).toString()
    private fun usage() = JSONObject().put("choices",JSONArray()).put("usage",JSONObject().put("prompt_tokens",12).put("completion_tokens",7)
        .put("completion_tokens_details",JSONObject().put("reasoning_tokens",3))).toString()
    private fun events(vararg values: String, newline: String = "\n") = values.joinToString("") {"data: $it$newline$newline"}
    private fun read(text:String, updates:MutableList<AgentStreamText> = mutableListOf(), secrets:List<String> = emptyList()):JSONObject =
        AgentChatStream(AgentRequest(),secrets,updates::add).read(text.byteInputStream())

    @Test fun fragmentedUtf8AndAllSseLineEndingsPreserveTextAndUsage() {
        for(newline in listOf("\n","\r\n","\r")) for(size in listOf(1,2,3,7,31)) {
            val bytes=("\uFEFF: heartbeat$newline$newline"+events(chunk(JSONObject().put("reasoning_content","先看")),
                chunk(JSONObject().put("content","你好🙂")),chunk(end="stop"),usage(),"[DONE]",newline=newline)).toByteArray()
            val input=object:ByteArrayInputStream(bytes) {override fun read(b:ByteArray,off:Int,len:Int)=super.read(b,off,minOf(size,len))}
            val updates=mutableListOf<AgentStreamText>();val r=AgentChatStream(AgentRequest(),onText=updates::add).read(input)
            val m=r.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            assertEquals("你好🙂",m.getString("content"));assertEquals("先看",m.getString("reasoning_content"))
            assertEquals(12,r.getJSONObject("usage").getInt("prompt_tokens"))
            assertTrue(updates.any {!it.incomplete && it.text=="你好🙂"})
        }
    }

    @Test fun multilineDataCommentsAndUnknownEventFieldsAreFramedByBlankLines() {
        val json=chunk(JSONObject().put("content","OK"))
        val wire=": heartbeat\nid: ignored\nretry: 1\ndata: ${json.substringBefore(':')}:\ndata: ${json.substringAfter(':')}\n\n"+
            events(chunk(end="stop"),"[DONE]")
        assertEquals("OK",read(wire).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))
    }

    @Test fun toolFragmentsMergeByIndexAndRemainUnexecutedDuringReception() {
        fun part(i:Int,name:String?=null,args:String?=null) = JSONObject().put("index",i).apply {
            if(name!=null) put("id","call$i").put("type","function")
            put("function",JSONObject().apply {name?.let {put("name",it)};args?.let {put("arguments",it)}})
        }
        val r=read(events(chunk(JSONObject().put("tool_calls",JSONArray().put(part(0,"WORKSPACE_LIST","{\"pa"))
            .put(part(1,"WORKSPACE_LIST","{\"path\":\"x")))),
            chunk(JSONObject().put("tool_calls",JSONArray().put(part(1,args="\"}")).put(part(0,args="th\":\".\"}")))),
            chunk(end="tool_calls"),usage(),"[DONE]"))
        val calls=r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONArray("tool_calls")
        assertEquals(2,calls.length());assertEquals("{\"path\":\".\"}",calls.getJSONObject(0).getJSONObject("function").getString("arguments"))
        assertEquals("{\"path\":\"x\"}",calls.getJSONObject(1).getJSONObject("function").getString("arguments"))
    }

    @Test fun missingDoneOrUnterminatedLastEventKeepsPartialTextAndRejectsReply() {
        for(tail in listOf("", "data: [DONE]", "data: [DONE]\n")) {
            val updates=mutableListOf<AgentStreamText>()
            val error=assertThrows(AgentClientException::class.java) {read(events(chunk(JSONObject().put("content","Partial")),chunk(end="stop"))+tail,updates)}
            assertEquals("model_stream_incomplete",error.stage)
            assertTrue(updates.isNotEmpty());assertTrue(updates.all {it.incomplete})
        }
    }

    @Test fun secretSplitAcrossEveryBoundaryAndTextKindsNeverReachesPresentation() {
        val secret="fixture-private-key"
        for(split in 1 until secret.length) for(crossKind in listOf(false,true)) {
            val updates=mutableListOf<AgentStreamText>()
            val body=events(chunk(JSONObject().put(if(crossKind) "reasoning_content" else "content","prefix "+secret.take(split))),
                chunk(JSONObject().put("content",secret.drop(split)+" suffix")),chunk(end="stop"),"[DONE]")
            val r=read(body,updates,listOf(secret))
            assertTrue(updates.none {secret in it.text});assertFalse(r.toString().contains(secret))
            assertFalse(updates.last {it.reasoning==crossKind}.text.contains("prefix "+secret.take(split)))
        }
    }

    @Test fun incompleteSecretsAndGenerationLimitStayMarkedPartial() {
        val updates=mutableListOf<AgentStreamText>()
        read(events(chunk(JSONObject().put("content","prefix fixture-")),chunk(end="length"),usage(),"[DONE]"),updates,listOf("fixture-private-key"))
        assertTrue(updates.all {it.incomplete});assertTrue(updates.none {"fixture-" in it.text})
    }

    @Test fun invalidSchemaAndResourceLimitsFailClosed() {
        val vectors=listOf(
            "data: {bad}\n\n",
            events("{\"error\":{\"message\":\"untrusted\"}}"),
            events("{\"choices\":[{\"index\":1,\"delta\":{}}]}"),
            events(chunk(JSONObject().put("content",JSONObject()))),
            events(chunk(JSONObject().put("content","x")),"[DONE]"),
            events(usage()),
            events(chunk(end="stop"),usage(),usage(),"[DONE]"),
            events(chunk(end="stop"),chunk(JSONObject().put("content","late")),"[DONE]"),
            events(chunk(JSONObject().put("tool_calls",JSONArray().put(JSONObject().put("index",4))))),
            events(chunk(JSONObject().put("tool_calls",JSONArray().put(JSONObject().put("index",1).put("function",JSONObject().put("name","X"))))),chunk(end="tool_calls")),
            "data: "+"x".repeat(65537)+"\n\n",
            events(*Array(10) {chunk(JSONObject().put(if(it%2==0) "content" else "reasoning_content","x"))})
        )
        for(wire in vectors) assertThrows(AgentClientException::class.java) {read(wire)}
        val invalid=byteArrayOf(0xC3.toByte(),0x28)
        assertEquals("STREAM_INVALID_UTF8",assertThrows(AgentClientException::class.java) {AgentChatStream(AgentRequest()).read(ByteArrayInputStream(invalid))}.message)
    }

    @Test fun cancellationWhileReadingDoesNotReturnACompleteReply() {
        val request=AgentRequest();var at=0
        val bytes=events(chunk(JSONObject().put("content","value"))).toByteArray()
        val input=object:InputStream() {override fun read():Int {if(at==bytes.size) {request.cancel();return -1};return bytes[at++].toInt() and 255}}
        assertThrows(java.util.concurrent.CancellationException::class.java) {AgentChatStream(request).read(input)}
    }

    @Test fun clientWaitsForProtocolEndBeforeProposalAndPreservesBudgetOnEveryTerminalPath() {
        for(mode in listOf("done","eof","malformed","cancel","missing_usage","length")) {
            val root=java.nio.file.Files.createTempDirectory("stream-draft-").toFile().canonicalFile
            val release=CountDownLatch(1)
            try {
                val source=root.resolve("text.txt").apply {writeText("Hello {name}\n")}
                val draft=TranslationDraft.open(source,"UTF-8","UTF-8");val request=AgentRequest()
                val plan=TranslationBatchPlan(0,1,1,1,32000,"Translate")
                val runner=TranslationBatchRunner(draft,TranslationBatchCommand(plan,false),"a".repeat(64),request,"test",{})
                val partial=CountDownLatch(1);val live=CountDownLatch(1);var error:Throwable?=null
                val updates=java.util.Collections.synchronizedList(mutableListOf<AgentStreamText>())
                val runtime=object:com.usefulunpacker.skills.AppSkillRuntime {
                    override fun skills()=emptyList<com.usefulunpacker.skills.AppSkillDefinition>()
                    override fun invokeSkill(name:String,input:JSONObject):com.usefulunpacker.skills.AppSkillResult=error("Unexpected file tool")
                }
                withPeer({socket,body->
                    assertTrue(body.getBoolean("stream"));assertTrue(body.getJSONObject("stream_options").getBoolean("include_usage"))
                    assertEquals(1,body.getJSONArray("tools").length())
                    val messages=body.getJSONArray("messages");val prepared=JSONObject(messages.getJSONObject(messages.length()-1).getString("content").substringAfter('\n'))
                    val args=JSONObject().put("revision",prepared.getJSONObject("batch").getString("revision"))
                        .put("translations",JSONArray(listOf("你好 {name}"))).toString()
                    val out=socket.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(events(chunk(JSONObject().put("reasoning_content","Check the selected rows"))).toByteArray());out.flush()
                    for((i,fragment) in args.chunked(3).withIndex()) {
                        val part=JSONObject().put("index",0).put("function",JSONObject().put("arguments",fragment))
                        if(i==0) {part.put("id","proposal").put("type","function");part.getJSONObject("function").put("name",TranslationTurn.PROPOSE)}
                        out.write(events(chunk(JSONObject().put("tool_calls",JSONArray().put(part)))).toByteArray())
                    }
                    out.flush();partial.countDown();check(release.await(3,TimeUnit.SECONDS))
                    out.write(events(chunk(end=if(mode=="length") "length" else "tool_calls")).toByteArray())
                    if(mode!="missing_usage") out.write(events(usage()).toByteArray())
                    if(mode=="malformed") out.write("data: {bad}\n\n".toByteArray())
                    if(mode!="eof") out.write(events("[DONE]").toByteArray())
                    out.flush()
                }) {endpoint->
                    val worker=thread {
                        try {
                            val client=AgentClient(endpoint,"model","",request)
                            runner.run {turn->
                                client.complete(emptyList(),"Translate",runtime,translation=turn,finishOnTranslationProposal=true,
                                    translationReference=TranslationContext.build(draft.document,turn.rows),streaming=true,
                                    onText={updates.add(it);live.countDown()},beforeRequest=runner::beforeRequest,onUsage=runner::usage,onTool={})
                            }
                        } catch(t:Throwable) {error=t}
                    }
                    try {
                        assertTrue(partial.await(3,TimeUnit.SECONDS));assertTrue(live.await(3,TimeUnit.SECONDS))
                        assertEquals("Hello {name}",draft.value(0));assertEquals("Hello {name}\n",source.readText())
                        if(mode=="cancel") request.cancel()
                    } finally {release.countDown();worker.join(5000)}
                    assertFalse(worker.isAlive)
                }
                assertEquals("Hello {name}\n",source.readText())
                val c=checkNotNull(draft.batch());assertEquals(1,c.requests)
                when(mode) {
                    "done" -> {assertNull(error);assertEquals(TranslationBatchStatus.COMPLETE,c.status);assertEquals("你好 {name}",draft.value(0));assertEquals(0L,c.estimated);assertEquals(12L,c.input)}
                    "missing_usage" -> {assertNull(error);assertEquals(TranslationBatchReason.USAGE_UNKNOWN,c.reason);assertTrue(c.estimated>0);assertEquals("你好 {name}",draft.value(0))}
                    "cancel" -> {assertNull(error);assertEquals(TranslationBatchStatus.CANCELLED,c.status);assertEquals("Hello {name}",draft.value(0));assertTrue(c.estimated>0)}
                    "length" -> {assertEquals("model_budget",(error as AgentClientException).stage);assertEquals("Hello {name}",draft.value(0));assertEquals(0L,c.estimated);assertEquals(12L,c.input)}
                    else -> {assertTrue(error is AgentClientException);assertEquals("Hello {name}",draft.value(0));assertTrue(c.estimated>0);assertEquals(0L,c.input)}
                }
            } finally {release.countDown();root.deleteRecursively()}
        }
    }

    @Test fun unsupportedStreamDoesNotRetryAsJsonOrExecuteTools() {
        withPeer({socket,body->
            assertTrue(body.getBoolean("stream"))
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
        }) {endpoint->
            val runtime=object:com.usefulunpacker.skills.AppSkillRuntime {
                override fun skills()=emptyList<com.usefulunpacker.skills.AppSkillDefinition>()
                override fun invokeSkill(name:String,input:JSONObject):com.usefulunpacker.skills.AppSkillResult=error("No tool may run")
            }
            val e=assertThrows(AgentClientException::class.java) {AgentClient(endpoint,"model","",AgentRequest()).complete(emptyList(),"Hi",runtime,streaming=true,onTool={})}
            assertEquals("STREAM_NOT_SUPPORTED",e.message)
        }
    }

    private fun withPeer(script:(java.net.Socket,JSONObject)->Unit,action:(java.net.URL)->Unit) {
        val server=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));val port=server.localPort
        val problem=java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val worker=thread(isDaemon=true) {
            try {
                server.accept().use {socket->
                    server.close() // an unexpected retry must fail immediately
                    socket.soTimeout=4000
                    val input=socket.getInputStream().buffered();var length=0
                    fun line()=buildString {while(true) {val b=input.read();if(b<0 || b==10) break;if(b!=13) append(b.toChar())}}
                    line()
                    while(true) {val value=line();if(value.isEmpty()) break;if(value.startsWith("Content-Length:",true)) length=value.substringAfter(':').trim().toInt()}
                    val bytes=ByteArray(length);java.io.DataInputStream(input).readFully(bytes)
                    script(socket,JSONObject(String(bytes,Charsets.UTF_8)))
                }
            } catch(t:Throwable) {if(t !is java.io.IOException) problem.set(t)}
        }
        try {action(checkNotNull(agentEndpoint("http://127.0.0.1:$port/v1")))}
        finally {server.close();worker.join(5000);problem.get()?.let {throw it}}
    }

    @Test fun transportStagesIdleHeartbeatAndTotalDeadlinesAreBoundedWithoutRetries() {
        for(kind in listOf("headers","body","idle","heartbeat","total")) {
            val accepted=CountDownLatch(1)
            ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use {server->
                val worker=thread(isDaemon=true) {
                    try {server.accept().use {socket->
                        accepted.countDown();socket.soTimeout=2000
                        val input=socket.getInputStream().bufferedReader();var length=0
                        while(true) {val line=input.readLine() ?: return@use;if(line.isEmpty()) break;if(line.startsWith("Content-Length:",true)) length=line.substringAfter(':').trim().toInt()}
                        repeat(length) {input.read()}
                        val out=socket.getOutputStream()
                        if(kind!="headers") {out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray());out.flush()}
                        if(kind=="idle") {out.write(events(chunk(JSONObject().put("content","live"))).toByteArray());out.flush()}
                        if(kind=="heartbeat" || kind=="total") repeat(100) {
                            out.write((if(kind=="heartbeat") ": ping\n\n" else events(chunk(JSONObject().put("content","x")))).toByteArray());out.flush();Thread.sleep(5)
                        } else Thread.sleep(400)
                    }} catch(_:Exception) { /* client deliberately closes this owned test socket */ }
                }
                val endpoint=checkNotNull(agentEndpoint("http://127.0.0.1:${server.localPort}/v1"))
                val timeout=AgentTransportTimeouts(connectMs=500,firstMs=100,idleMs=100,totalMs=if(kind=="total") 180 else 1000)
                val start=System.nanoTime()
                val e=assertThrows(AgentClientException::class.java) {AgentTransport.receive(endpoint,"","{}".toByteArray(),AgentRequest(),true,emptyList(),{},timeout)}
                assertTrue(accepted.await(1,TimeUnit.SECONDS));assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)<2500)
                assertEquals(when(kind) {"idle"->"model_receive";"total"->"model_deadline";else->"model_first_response"},e.stage)
                worker.join(2000)
            }
        }
    }
}
