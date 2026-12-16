package dev.xiaoman.agent

import dev.xiaoman.api.ToolProvider
import dev.xiaoman.api.ToolSpec
import dev.xiaoman.api.Agent
import dev.xiaoman.api.AgentConfig
import dev.xiaoman.api.AgentEvent
import dev.xiaoman.api.AgentListener
import dev.xiaoman.api.ChatMessage
import dev.xiaoman.api.ChatRequest
import dev.xiaoman.api.ChatRole
import dev.xiaoman.api.ContentPart
import dev.xiaoman.api.Device
import dev.xiaoman.api.LlmClient
import dev.xiaoman.api.LlmException
import dev.xiaoman.api.MemoryStore
import dev.xiaoman.api.Note
import dev.xiaoman.api.Observation
import dev.xiaoman.api.ReminderScheduler
import dev.xiaoman.api.ChatLogStore
import dev.xiaoman.api.PatientGaps
import dev.xiaoman.api.PatientStore
import dev.xiaoman.api.RecordStore
import dev.xiaoman.api.RosterStore
import dev.xiaoman.api.Sentinel
import dev.xiaoman.api.Skill
import dev.xiaoman.api.SkillChannel
import dev.xiaoman.api.SkillRepository
import dev.xiaoman.api.StopSignal
import dev.xiaoman.api.TaskStore
import dev.xiaoman.api.UserChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * The Xiaoman agent: chat turns with memory and phone tools ([handle]), and phone tasks run by
 * the operator loop or a skill flow ([runPhoneTask]). See docs/ARCHITECTURE.md.
 *
 * Conversation history is kept in memory, bounded to the last [HISTORY_LIMIT] user/assistant messages.
 */
class XiaomanAgent(
    private val chat: LlmClient,
    operator: LlmClient,
    device: Device,
    private val memory: MemoryStore,
    private val skills: SkillRepository,
    sentinel: Sentinel,
    private val users: UserChannel,
    private val reminders: ReminderScheduler,
    private val config: AgentConfig = AgentConfig(),
    private val persona: String = Prompts.DEFAULT_PERSONA,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
    /** Extra tools such as MCP servers; their names must not shadow the built-in ones. */
    private val externalTools: ToolProvider? = null,
    /** Clinical task store; when null the task_* tools are not offered at all. */
    private val tasks: TaskStore? = null,
    /** Today's ward table saved from the HIS photo; optional, only used by task_roster. */
    private val roster: RosterStore? = null,
    /** Generated TXT documents and templates; null hides record_save / template_read. */
    private val records: RecordStore? = null,
    /** 患者档案；null 时不提供 patient_* 工具，也不注入在院患者摘要。 */
    private val patients: PatientStore? = null,
    /** 对话落盘；null 时历史只在内存里（退出即失）。 */
    private val chatLog: ChatLogStore? = null,
) : Agent {
    private val loop = OperatorLoop(operator, device, sentinel, users, config)
    private val flows = FlowRunner(loop, users)
    private val historyLock = Mutex()
    private val history = ArrayDeque<ChatMessage>()
    private var restored = false

    override suspend fun handle(userMessage: String, listener: AgentListener, stop: StopSignal) =
        handle(userMessage, emptyList(), listener, stop)

    /** Chat turn with pictures from the user's camera or gallery. */
    override suspend fun handleWithImages(
        userMessage: String,
        images: List<ContentPart.Image>,
        listener: AgentListener,
        stop: StopSignal,
    ) = handle(userMessage, images, listener, stop)

    private suspend fun handle(
        userMessage: String,
        images: List<ContentPart.Image>,
        listener: AgentListener,
        stop: StopSignal,
    ) {
        val taskId = idFactory()
        val emit: (AgentEvent) -> Unit = listener::onEvent
        val tools = ChatTools(
            memory = memory,
            skills = skills,
            clock = clock,
            reminders = reminders,
            external = externalTools,
            phoneTasks = config.phoneTasks,
            phoneTask = { goal, skill -> runPhoneTask(goal, skill, listener, stop) },
            tasks = tasks,
            roster = roster,
            records = records,
            patients = patients,
            users = users,
        )
        try {
            restoreHistoryOnce()
            val builtIn = builtInSpecs()
            val toolSpecs = builtIn + externalSpecs()
            val system = ChatMessage.system(systemPrompt(userMessage, hasExternalTools = toolSpecs.size > builtIn.size))
            val past = historyLock.withLock { history.toList() }
            val turn = mutableListOf(ChatMessage(ChatRole.USER, listOf(ContentPart.Text(userMessage)) + images))
            var lastText: String? = null
            var finalText: String? = null
            for (round in 0..MAX_TOOL_ROUNDS) {
                val offerTools = round < MAX_TOOL_ROUNDS
                val response = chat.complete(
                    ChatRequest(listOf(system) + past + turn, tools = if (offerTools) toolSpecs else emptyList()),
                )
                val text = response.text.trim()
                if (response.toolCalls.isEmpty() || !offerTools) {
                    finalText = text.ifEmpty { if (response.toolCalls.isNotEmpty()) Prompts.TOOL_ROUNDS_EXCEEDED else "" }
                    break
                }
                if (text.isNotEmpty()) {
                    emit(AgentEvent.Reply(taskId, text))
                    lastText = text
                }
                turn += ChatMessage(ChatRole.ASSISTANT, listOf(ContentPart.Text(response.text)), toolCalls = response.toolCalls)
                for (call in response.toolCalls) {
                    turn += ChatMessage.tool(call.id, tools.execute(call, taskId, emit))
                }
                if (stop.stopped) break
            }
            if (!finalText.isNullOrEmpty()) emit(AgentEvent.Reply(taskId, finalText))
            // Images stay in this turn only: the history keeps a text note so later turns stay cheap.
            val historyText = if (images.isEmpty()) userMessage else "$userMessage（附图 ${images.size} 张）"
            remember(historyText, finalText?.takeIf { it.isNotEmpty() } ?: lastText)
        } catch (e: LlmException) {
            emit(AgentEvent.Failed(taskId, Prompts.llmFailed(e)))
        }
    }

    override suspend fun runPhoneTask(goal: String, skillName: String?, listener: AgentListener, stop: StopSignal): AgentEvent.PhoneTaskFinished {
        val taskId = idFactory()
        fun finish(success: Boolean, summary: String, steps: Int) =
            AgentEvent.PhoneTaskFinished(taskId, success, summary, steps).also(listener::onEvent)

        val wanted = skillName?.trim()?.takeIf { it.isNotEmpty() }
        val skill = wanted?.let { quietly(null) { skills.get(it) } }
        if (skill?.channel == SkillChannel.CHAT) return finish(false, "${Prompts.CHAT_SKILL_PHONE_REFUSED}：${skill.name}", 0)
        if (skill != null) listener.onEvent(AgentEvent.SkillChosen(taskId, skill.name))
        listener.onEvent(AgentEvent.PhoneTaskStarted(taskId, goal, skill?.name))
        if (wanted != null && skill == null) return finish(false, "${Prompts.SKILL_NOT_FOUND}：$wanted", 0)

        val task = TaskRun(taskId, goal, skill, listener, stop)
        val outcome = try {
            task.references = references(skill)
            task.howto = howto(goal, skill)
            val flow = skill?.flow
            if (flow != null && flow.steps.isNotEmpty()) flows.run(task, flow) else loop.run(task)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            val message = Prompts.operatorLlmFailed(e)
            listener.onEvent(AgentEvent.Failed(taskId, message))
            LoopOutcome(false, message)
        } catch (e: Exception) {
            // e.g. the accessibility service is not connected: device.observe() throws.
            val message = e.message?.takeIf { it.isNotBlank() } ?: Prompts.UNEXPECTED_ERROR
            listener.onEvent(AgentEvent.Failed(taskId, message))
            LoopOutcome(false, message)
        }
        if (outcome.success && config.learnFromSuccess) quietly(Unit) { learn(task) }
        return finish(outcome.success, outcome.summary, task.steps)
    }

    private fun builtInSpecs(): List<ToolSpec> = AgentTools.specs.filter { spec ->
        (config.phoneTasks || spec.name != AgentTools.PHONE_TASK) &&
            (tasks != null || spec.name !in TASK_TOOLS) &&
            (records != null || spec.name !in RECORD_TOOLS) &&
            (patients != null || spec.name !in PATIENT_TOOLS)
    }

    /** External tools that do not clash with built-in names; a failing provider simply offers nothing. */
    private suspend fun externalSpecs(): List<ToolSpec> {
        val provider = externalTools ?: return emptyList()
        val builtIn = AgentTools.specs.map { it.name }.toSet()
        return try {
            provider.specs().filter { it.name !in builtIn }.distinctBy { it.name }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    private suspend fun systemPrompt(userMessage: String, hasExternalTools: Boolean = false): String = buildString {
        append(persona.trim())
        if (hasExternalTools) append("\n").append(Prompts.EXTERNAL_TOOLS_HINT)
        append("\n\n").append(Prompts.nowSection(ReminderTimes.promptNow(clock())))
        val list = quietly(emptyList()) { skills.list() }
        if (config.phoneTasks) {
            append("\n\n").append(Prompts.SKILLS_HEADER).append('\n')
            val phoneSkills = list.filter { it.channel != SkillChannel.CHAT }
            if (phoneSkills.isEmpty()) append(Prompts.NO_SKILLS)
            else phoneSkills.forEach { append("- ").append(it.name).append(": ").append(it.description).append('\n') }
        }
        val chatSkills = list.filter { it.channel == SkillChannel.CHAT }
        if (chatSkills.isNotEmpty()) {
            append("\n\n").append(Prompts.CHAT_SKILLS_HEADER).append('\n').append(Prompts.CHAT_SKILLS_HINT)
            var remaining = MAX_CHAT_SKILLS_CHARS
            for (skill in chatSkills) {
                append("\n\n### ").append(skill.name).append("：").append(skill.description)
                if (remaining <= 0) continue
                val instructions = skill.instructions.take(MAX_CHAT_SKILL_CHARS).take(remaining)
                if (instructions.isNotEmpty()) append('\n').append(instructions)
                remaining -= instructions.length
                // References share the workflow budget so many notes cannot inflate the prompt.
                for (ref in skill.memoryRefs) {
                    if (remaining <= 0) break
                    val note = quietly(null) { memory.read(ref) } ?: continue
                    val text = NoteText.forPrompt(note).take(remaining)
                    append("\n\n").append(text)
                    remaining -= text.length
                }
            }
        }
        val wards = patients?.let { quietly(emptyList()) { it.all() } }.orEmpty()
        if (wards.isNotEmpty()) {
            val localToday = java.time.Instant.ofEpochMilli(clock()).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            append("\n\n").append(Prompts.patientsSection(wards, localToday, MAX_PATIENTS_IN_PROMPT))
        }
        val generated = records?.let { quietly(emptyList()) { it.list() } }.orEmpty()
        if (generated.isNotEmpty()) {
            append("\n\n").append(Prompts.recordsSection(generated.take(MAX_RECORDS_IN_PROMPT)))
        }
        val today = java.time.Instant.ofEpochMilli(clock()).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val hits = quietly(emptyList()) { memory.search(userMessage, MEMORY_HITS) }.filter { !it.expired(today) }
        if (hits.isNotEmpty()) {
            append("\n\n").append(Prompts.MEMORY_HEADER).append('\n')
            hits.forEach {
                append("- ").append(Prompts.memoryTag(it.kind, it.validUntil))
                    .append(' ').append(it.title).append(" (").append(it.permalink).append("): ")
                    .append(it.snippet.replace('\n', ' ')).append('\n')
            }
        }
    }.trimEnd()

    /** 第一次开口时把磁盘上的最近对话读回内存，重装/重启都接得上。 */
    private suspend fun restoreHistoryOnce() {
        if (restored) return
        restored = true
        val store = chatLog ?: return
        val turns = quietly(emptyList()) { store.recent(HISTORY_LIMIT) }
        if (turns.isEmpty()) return
        historyLock.withLock {
            history.clear()
            turns.forEach { t ->
                history.addLast(if (t.role == "user") ChatMessage.user(t.text) else ChatMessage.assistant(t.text))
            }
        }
    }

    private suspend fun remember(userMessage: String, reply: String?) = historyLock.withLock {
        history.addLast(ChatMessage.user(userMessage))
        if (!reply.isNullOrBlank()) history.addLast(ChatMessage.assistant(reply))
        chatLog?.append("user", userMessage)
        if (!reply.isNullOrBlank()) chatLog?.append("assistant", reply)
        while (history.size > HISTORY_LIMIT) history.removeFirst()
        // Never start the window with an assistant message.
        while (history.firstOrNull()?.role == ChatRole.ASSISTANT) history.removeFirst()
    }

    private suspend fun references(skill: Skill?): String {
        if (skill == null) return ""
        return skill.memoryRefs.mapNotNull { ref -> quietly(null) { memory.read(ref) }?.let { NoteText.forPrompt(it) } }.joinToString("\n\n")
    }

    /** `howto` notes for the goal: the skill's own note first, then search hits of type howto. */
    private suspend fun howto(goal: String, skill: Skill?): String {
        val notes = LinkedHashMap<String, Note>()
        skill?.let { s -> quietly(null) { memory.read(howtoPermalink(s.name)) }?.let { notes[it.permalink] = it } }
        for (hit in quietly(emptyList()) { memory.search(goal, MEMORY_HITS) }) {
            if (notes.size >= MAX_HOWTO_NOTES) break
            if (hit.permalink in notes) continue
            quietly(null) { memory.read(hit.permalink) }?.takeIf { it.type == HOWTO_TYPE }?.let { notes[it.permalink] = it }
        }
        return notes.values.take(MAX_HOWTO_NOTES).joinToString("\n\n") { NoteText.forPrompt(it, maxChars = 800) }
    }

    /** Records the successful path as `- [path] a → b → c #skill` in `howto/<skill-or-app>`. */
    private suspend fun learn(task: TaskRun) {
        if (task.path.isEmpty()) return
        val key = task.skill?.name ?: task.launchedPackage ?: task.lastPackage ?: return
        val permalink = howtoPermalink(key)
        val observation = Observation(PATH_CATEGORY, task.path.joinToString(" → "), tags = listOf(key))
        val existing = memory.read(permalink)
        if (existing != null) {
            if (existing.observations.any { it.category == observation.category && it.content == observation.content }) return
            memory.appendObservation(permalink, observation)
        } else {
            val title = "$key 操作路径"
            memory.write(
                Note(
                    title = title,
                    permalink = permalink,
                    type = HOWTO_TYPE,
                    tags = listOf(HOWTO_TYPE),
                    body = NoteText.body(title, listOf(observation), emptyList()),
                    observations = listOf(observation),
                    updatedAtMillis = clock(),
                ),
            )
        }
        task.emit(AgentEvent.MemoryUpdated(task.taskId, permalink))
    }

    private suspend fun <T> quietly(default: T, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        default
    }

    companion object {
        const val MAX_TOOL_ROUNDS = 8
        const val HISTORY_LIMIT = 40
        const val MEMORY_HITS = 5
        const val HOWTO_TYPE = "howto"
        const val PATH_CATEGORY = "path"
        private const val MAX_HOWTO_NOTES = 3
        const val MAX_CHAT_SKILL_CHARS = 5000
        const val MAX_CHAT_SKILLS_CHARS = 8000

        /** How many saved record names ride along in the system prompt. */
        const val MAX_RECORDS_IN_PROMPT = 12

        /** 在院患者进提示词的上限，超出的靠 patient_list 查。 */
        const val MAX_PATIENTS_IN_PROMPT = 15
        private val TASK_TOOLS = setOf(
            AgentTools.TASK_ADD,
            AgentTools.TASK_LIST,
            AgentTools.TASK_DONE,
            AgentTools.TASK_UPDATE,
            AgentTools.TASK_ROSTER,
            AgentTools.DAY_CLOSE,
        )

        private val PATIENT_TOOLS = setOf(
            AgentTools.PATIENT_LIST, AgentTools.PATIENT_UPDATE, AgentTools.PATIENT_ARCHIVE, AgentTools.PATIENT_ADMIT,
        )

        private val RECORD_TOOLS = setOf(
            AgentTools.RECORD_SAVE, AgentTools.TEMPLATE_READ, AgentTools.TEMPLATE_SAVE,
            AgentTools.RECORD_LIST, AgentTools.RECORD_READ,
        )

        fun howtoPermalink(key: String) = "howto/$key"
    }
}
