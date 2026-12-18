package me.rerere.rikkahub.data.tavern

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.TavernProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TavernPromptCompilerTest {
    @Test
    fun matchesTauriTavernChatCompletionReference() = runBlocking {
        val profile = TavernProfile(
            card = json(
                """
                {
                  "spec": "chara_card_v3",
                  "spec_version": "3.0",
                  "data": {
                    "name": "Mira",
                    "description": "DESC-{{char}}-{{user}}",
                    "personality": "PERSONA-CALM",
                    "scenario": "SCENE-LANTERN",
                    "first_mes": "GREETING-PRIMARY {{user}}",
                    "alternate_greetings": ["GREETING-ALT-ONE {{user}}", "GREETING-ALT-TWO {{user}}"],
                    "mes_example": "<START>\n{{user}}: EXAMPLE-QUESTION\n{{char}}: EXAMPLE-ANSWER",
                    "character_book": {
                      "name": "Mira Lore",
                      "scan_depth": 2,
                      "recursive_scanning": true,
                      "entries": [
                        {"id": 0, "keys": ["ember key"], "content": "LORE-BEFORE recurse key",
                         "enabled": true, "insertion_order": 100, "position": "before_char",
                         "extensions": {"position": 0, "probability": 100}},
                        {"id": 1, "keys": ["recurse key"], "content": "LORE-DEPTH {{char}}",
                         "enabled": true, "insertion_order": 90, "position": "after_char",
                         "extensions": {"position": 4, "depth": 1, "role": 0, "probability": 100}},
                        {"id": 2, "keys": ["absent key"], "content": "LORE-INACTIVE",
                         "enabled": true, "insertion_order": 80, "position": "after_char",
                         "extensions": {"position": 1, "probability": 100}}
                      ]
                    }
                  }
                }
                """
            ),
            preset = json(
                """
                {"temperature": 0.37, "top_p": 0.79, "openai_max_tokens": 192,
                 "frequency_penalty": 0, "presence_penalty": 0, "stream_openai": false,
                 "world_info_depth": 2, "world_info_recursive": true, "world_info_max_recursion_steps": 3}
                """
            ),
        )
        val greeting = UIMessage.assistant("GREETING-ALT-ONE {{user}}")
        val user = UIMessage.user("Inspect the ember key.")
        val prompt = TavernPromptCompiler.compile(profile, listOf(greeting, user), "")
        assertEquals(
            listOf(
                "Write Mira's next reply in a fictional chat between Mira and User.",
                "LORE-BEFORE recurse key",
                "DESC-Mira-User",
                "PERSONA-CALM",
                "SCENE-LANTERN",
                "[Example Chat]",
                "EXAMPLE-QUESTION",
                "EXAMPLE-ANSWER",
                "[Start a new Chat]",
                "GREETING-ALT-ONE User",
                "LORE-DEPTH Mira",
                "Inspect the ember key.",
            ),
            prompt.messages.map { it.tavernText() },
        )
        assertEquals("example_user", prompt.messages[6].requestName)
        assertEquals("example_assistant", prompt.messages[7].requestName)
        assertEquals(MessageRole.ASSISTANT, prompt.messages[9].role)
        assertEquals(greeting.id, prompt.messages[9].id)
        assertEquals(user.id, prompt.messages[11].id)
        assertEquals(listOf("0", "1"), prompt.evidence.worldInfo.map { it.entryId })
        assertEquals(0.37f, prompt.settings.temperature)
        assertEquals(0.79f, prompt.settings.topP)
        assertEquals(192, prompt.settings.maxTokens)
        assertEquals("GREETING-ALT-ONE {{user}}", greeting.toText())
    }

    @Test
    fun preservesToolBatchAndAppliesOrderedOverridesAndAttach() = runBlocking {
        val profile = TavernProfile(
            card = json(
                """
                {"name": "Mira", "system_prompt": "{{original}} with {{persona}}",
                 "post_history_instructions": "{{original}}. Respect {{user}}"}
                """
            ),
            persona = json("""{"name":"Ren","description":{"description":"Ren is a cartographer","position":0}}"""),
            preset = json(
                """
                {
                  "new_chat_prompt": "",
                  "prompts": [
                    {"identifier":"main","content":"Lead {{char}}"},
                    {"identifier":"keep","role":"user","content":"RELATIVE"},
                    {"identifier":"hidden","content":"HIDDEN"},
                    {"identifier":"jailbreak","content":"CHECK"},
                    {"identifier":"attach","injection_position":2,"attach_role":"user","attach_index":-1,
                     "attach_side":"end","content":"ATTACHED"},
                    {"identifier":"depth","injection_position":1,"injection_depth":1,"role":"assistant","content":"DEPTH"}
                  ],
                  "prompt_order": [
                    {"character_id":100000,"order":[{"identifier":"hidden","enabled":true}]},
                    {"character_id":100001,"order":[
                      {"identifier":"main","enabled":true},{"identifier":"hidden","enabled":false},
                      {"identifier":"keep","enabled":true},{"identifier":"chatHistory","enabled":true},
                      {"identifier":"jailbreak","enabled":true},{"identifier":"attach","enabled":true},
                      {"identifier":"depth","enabled":true}
                    ]}
                  ]
                }
                """
            ),
        )
        val first = UIMessage.user("FIRST")
        val tools = listOf(
            UIMessagePart.Tool("call-a", "lookup", """{"q":"a"}""", listOf(UIMessagePart.Text("RESULT-A"))),
            UIMessagePart.Tool("call-b", "lookup", """{"q":"b"}""", listOf(UIMessagePart.Text("RESULT-B"))),
        )
        val toolBatch = UIMessage(role = MessageRole.ASSISTANT, parts = tools)
        val user = UIMessage.user("LATEST")
        val prompt = TavernPromptCompiler.compile(profile, listOf(first, toolBatch, user), "NATIVE")
        assertEquals(
            listOf("NATIVE", "Lead Mira with Ren is a cartographer", "RELATIVE", "FIRST",
                "", "DEPTH", "LATEST\n\nATTACHED", "CHECK. Respect Ren", "Ren is a cartographer"),
            prompt.messages.map { it.tavernText() },
        )
        assertEquals(first.id, prompt.messages[3].id)
        assertEquals(toolBatch, prompt.messages[4])
        assertEquals(MessageRole.ASSISTANT, prompt.messages[5].role)
        assertTrue(prompt.evidence.components.any { it.identifier == "attach" && it.messageId == user.id })
    }

    @Test
    fun javascriptRegexRespectsPromptDepthStoredAndDisplayScopes() = runBlocking {
        val profile = TavernProfile(
            card = json(
                """
                {"name":"Mira","extensions":{"regex_scripts":[
                  {"id":"prompt","findRegex":"/(?<stem>KEY)=(\\w+)/g","replaceString":"$<stem> $2 {{char}}",
                   "placement":[1],"promptOnly":true,"maxDepth":0},
                  {"id":"stored","findRegex":"/RAW/g","replaceString":"STORED","placement":[1]},
                  {"id":"display","findRegex":"/RAW/g","replaceString":"DISPLAY","placement":[1],"markdownOnly":true,"maxDepth":0}
                ]}}
                """
            ),
        )
        val earlier = UIMessage.user("KEY=old")
        val latest = UIMessage.user("KEY=new RAW")
        val prompt = TavernPromptCompiler.compile(profile, listOf(earlier, latest), "")
        assertEquals(
            listOf("KEY=old", "KEY new Mira RAW"),
            prompt.messages.filterNot { it.isSynthetic }.map { it.toText() }
        )
        assertTrue(prompt.evidence.failedRegexScripts.isEmpty())
        assertEquals("KEY=new STORED", TavernPromptCompiler.transformStoredMessage(profile, latest).toText())
        assertEquals(
            "KEY=new RAW",
            TavernPromptCompiler.transformStoredMessage(profile, latest, isEdit = true).toText()
        )
        assertEquals(
            "KEY=new DISPLAY",
            TavernPromptCompiler.transformDisplayMessage(profile, latest, depth = 0).toText()
        )
        assertEquals("KEY=new RAW", TavernPromptCompiler.transformDisplayMessage(profile, latest, depth = 2).toText())
        assertEquals("KEY=new RAW", latest.toText())
        assertFalse(prompt.messages.last().isSynthetic)
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun stripsToolBearingPastStepsOnlyWhenBothPresetSwitchesAreOn() = runBlocking {
        val firstQuestion = UIMessage.user("What happened earlier?")
        val oldToolA = completedTool("old-a", "OLD RESULT ONE")
        val oldToolB = completedTool("old-b", "OLD RESULT TWO")
        val oldReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Earlier calling text"),
                oldToolA,
                UIMessagePart.Text("Earlier second calling text"),
                oldToolB,
                UIMessagePart.Text("Plain ending to earlier reply"),
                UIMessagePart.Image("content://fixture/earlier-ending"),
            ),
        )
        val oldToolOnly =
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(completedTool("old-c", "OLD RESULT THREE")))
        val newQuestion = UIMessage.user("Check again")
        val activeReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Current first batch"),
                completedTool("active-a", "ACTIVE RESULT ONE"),
                completedTool("active-b", "ACTIVE RESULT TWO"),
                UIMessagePart.Text("Current second batch"),
                completedTool("active-c", "ACTIVE RESULT THREE"),
            ),
        )
        val path = listOf(firstQuestion, oldReply, oldToolOnly, newQuestion, activeReply)
        val profile = TavernProfile(card = json("""{"name":"Mira"}"""))
        fun profileWithFlags(calling: Boolean, strip: Boolean) = profile.copy(
            preset = json(
                """{"function_calling":$calling,"strip_old_tool_calls":$strip}"""
            )
        )

        for (control in listOf(profile, profileWithFlags(false, true), profileWithFlags(true, false))) {
            val prompt = TavernPromptCompiler.compile(control, path, "")
            assertEquals(path, prompt.messages.filterNot { it.isSynthetic })
            assertTrue(prompt.evidence.historicalToolExclusions.isEmpty())
        }

        val enabled = profileWithFlags(true, true)
        val prompt = TavernPromptCompiler.compile(enabled, path, "")
        val expectedOldReply = oldReply.copy(parts = oldReply.parts.takeLast(2))
        assertEquals(
            listOf(firstQuestion, expectedOldReply, newQuestion, activeReply),
            prompt.messages.filterNot { it.isSynthetic },
        )
        assertEquals(
            listOf(0, 1, 2, 3),
            prompt.evidence.historicalToolExclusions.filter {
                it.messageId == oldReply.id.toString()
            }.map { it.partIndex },
        )
        assertTrue(prompt.evidence.historicalToolExclusions.any { it.messageId == oldToolOnly.id.toString() })
        assertEquals(listOf(oldToolA, oldToolB), oldReply.getTools())

        // Removing or reordering the latest user in the Context preview must not reclassify earlier tools as current.
        val reorderedSelection = listOf(activeReply, firstQuestion, oldReply, oldToolOnly)
        val selected = TavernPromptCompiler.compile(enabled, reorderedSelection, "", toolTurnHistory = path)
        assertEquals(
            listOf(activeReply, firstQuestion, expectedOldReply),
            selected.messages.filterNot { it.isSynthetic }
        )
    }

    private fun completedTool(id: String, result: String) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "lookup",
        input = """{"query":"$id"}""",
        output = listOf(UIMessagePart.Text(result)),
    )
}
