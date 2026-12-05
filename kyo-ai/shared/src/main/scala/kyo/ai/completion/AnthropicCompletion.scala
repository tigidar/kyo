package kyo.ai.completion

import kyo.*
import kyo.Json
import kyo.Json.JsonSchema
import kyo.Schema
import kyo.Structure
import kyo.Tool
import kyo.ai.*
import kyo.ai.Context.{Message as ContextMessage, *}

/** The Anthropic completion backend (the `/messages` API).
  *
  * Serializes the conversation to the Anthropic request shape via typed `Content` DTOs that `Json.encode`
  * emits directly: the first context message is lifted into the top-level `system` field, the rest map to
  * user/assistant `Message`s, a tool result becomes a USER-role message with a `tool_result` block (marked
  * `is_error` when the tool failed), and a user message serializes as a document-then-text-then-image content
  * list, each image with its own media type. (A document for an entry that does not declare documents never
  * reaches a wire: the eval loop refuses it, see `Completion.documentsAccepted`.) A reply's `tool_use.input` is an
  * arbitrary object, carried as a `Structure.Value` and re-encoded to the raw argument JSON the `Call`
  * contract expects. On an entry that declares `structuredOutput`, a request that offers the result tool alone
  * asks for the result as a JSON-schema response format (`output_config.format`) instead, and the reply's text
  * becomes the result call the eval loop expects (see `structuredFormat`). Transport failures surface as
  * `Abort[HttpException]`. The transport deadline for one attempt is installed here; the eval loop adds the
  * call's own deadline, which covers its retries.
  */
private[completion] object AnthropicCompletion extends Completion:

    import internal.*

    def apply(
        config: Config,
        context: Context,
        tools: Chunk[Tool.internal.Info[?, ?, LLM]],
        resultSchema: Maybe[JsonSchema] = Absent
    )(using Frame): Completion.Reply < (LLM & Async & Abort[HttpException | AIGenException]) =
        // One request, the same shape the Claude Code backend sends: thinking stays on and the result tool is
        // OFFERED rather than forced (a forced tool_choice is incompatible with thinking), so the model reasons
        // and serializes the result in one turn. The interleaved-thinking beta `fetch` installs lets that turn
        // spend its full thinking budget instead of self-limiting to a shallow first guess.
        val req = Request(context, config, tools, resultSchema)
        fetch(config, req).map(read(config, req.output_config.exists(_.format.nonEmpty), _, _))
    end apply

    /** The strict result schema a request asks for as its response format, or `Absent` for the tool path.
      *
      * Present only on an entry that declares `structuredOutput`, on a request whose one tool is the result
      * tool (the forced-result turn, a stream, a generation without user tools), and when the schema has a
      * strict form: a schema `StrictSchema.result` cannot transform keeps the advisory tool path of the
      * entry. Both the plain and the streaming request read this, so they cannot disagree.
      */
    private def structuredFormat(
        config: Config,
        tools: Chunk[Tool.internal.Info[?, ?, LLM]],
        resultSchema: Maybe[JsonSchema]
    )(using Frame): Maybe[Structure.Value] =
        if !config.structuredOutput then Absent
        else
            tools.toList match
                case List(only) if only.name == Completion.resultToolName =>
                    StrictSchema.result(resultSchema.getOrElse(only.wireInputSchema), allowMaps = false).toMaybe
                case _ => Absent

    // The reply's own termination vocabulary, decoded here and nowhere else.
    private def stopReason(raw: Maybe[String]): Completion.StopReason =
        raw match
            case Present("max_tokens") => Completion.StopReason.MaxOutputTokens
            // The wire's ordinary ways of finishing. Naming them matters: an unrecognized value is logged
            // to surface new vocabulary, so leaving the everyday values out would fire that signal on every
            // successful reply and bury the one case it exists to surface.
            case Present("end_turn") | Present("tool_use") | Present("stop_sequence") =>
                Completion.StopReason.Completed
            // A server-side loop paused: it cannot occur without server tools, which this wire never offers.
            // Named so the unrecognized-value signal stays clean; `usable` logs it once at debug.
            case Present("pause_turn") => Completion.StopReason.Completed
            case Present(other)        => Completion.StopReason.Other(other)
            case Absent                => Completion.StopReason.Completed

    /** Whether a request on this config reasons: what the caller asked, or a model that cannot stop.
      *
      * The one place the condition lives. The activation field, the forced tool choice, strict decoding, the
      * temperature and the interleaved-thinking header all read it, so an entry that cannot switch reasoning
      * off gets a request built exactly as a reasoning-on request, and none of them can disagree. An entry
      * that does not reason at all is never active, whatever the caller asked.
      */
    private[completion] def reasoningActive(config: Config): Boolean =
        config.modelReasoning != Config.ReasoningEncoding.Unavailable &&
            (config.reasoningEnabled || config.reasoningOff == Config.ReasoningOff.CannotSwitchOff)

    /** The provider declined the request: a typed failure, never an empty usable reply. */
    private def refusal(config: Config, details: Maybe[StopDetails])(using Frame): AIRefusalException =
        AIRefusalException(config.provider.name, details.flatMap(_.category), details.flatMap(_.explanation))

    private def read(config: Config, structured: Boolean, response: Response, raw: RawReply)(using
        Frame
    ): Completion.Reply < (LLM & Sync & Abort[AIGenException]) =
        response.stop_reason match
            // A declined request carries nothing to act on; the loop must not repair or retry it.
            case Present("refusal") => Abort.fail(refusal(config, response.stop_details))
            case _                  => usable(config, structured, response, raw)

    private def usable(config: Config, structured: Boolean, response: Response, raw: RawReply)(using
        Frame
    ): Completion.Reply < (LLM & Sync) =
        val (text, calls) =
            if structured then structuredResult(response)
            else (textOf(response), Replay.attach(callsOf(response), raw.content))
        val stop = stopReason(response.stop_reason)
        // What a ceiling stop MEANS is decided by the eval loop, not here: telling a usable reply apart needs
        // the tool payload, which belongs to the tool loop. The reason rides along so the policy is decided once.
        val surfaced =
            stop match
                // An unfamiliar stop value must never fail a usable reply, but it is worth surfacing: the
                // first sign a provider added vocabulary this decode does not yet understand.
                case Completion.StopReason.Other(raw) =>
                    Log.debug(s"kyo-ai ${config.provider.name} unrecognized stop reason: $raw")
                case _ if response.stop_reason.contains("pause_turn") =>
                    Log.debug(s"kyo-ai ${config.provider.name} stop reason pause_turn read as completed (no server tools are offered)")
                case _ => Kyo.unit
        val usage = response.usage.fold(AIStats(0L, Absent, 0L, Absent, 1))(usageStats)
        surfaced.andThen(Completion.Reply(Chunk(AssistantMessage(text, calls)), stop, usage))
    end usable

    /** The reply to a response-format request, as the result-tool turn the eval loop expects.
      *
      * The text IS the result envelope, so it becomes the arguments of one result call (the same `Call` shape a
      * `tool_use` reply gives) and the message keeps no text of its own. The id is derived from the reply's, so
      * the call and its synthetic result pair up in the transcript. No reasoning is kept for replay: the turn
      * held no real `tool_use`. A reply that still carries `tool_use` blocks keeps them as they are; an empty
      * text gives no call, and the loop's force-result repair covers it.
      */
    private def structuredResult(response: Response)(using Frame): (String, Chunk[Call]) =
        val text = textOf(response)
        callsOf(response) match
            case calls if calls.nonEmpty => (text, calls)
            case _ if text.isEmpty       => ("", Chunk.empty)
            case _                       => ("", Chunk(Call(CallId(s"${response.id}_result"), Completion.resultToolName, text)))
        end match
    end structuredResult

    /** This wire reports cache traffic BESIDE input_tokens, so the input total sums all three;
      * creation counts as read (a fresh read that populates the cache), not as cached. Reasoning is
      * never broken out of output_tokens on this wire, so the subset stays Absent.
      */
    private def usageStats(u: internal.Usage): AIStats =
        AIStats(
            inputTokens = u.input_tokens + u.cache_read_input_tokens.getOrElse(0L) + u.cache_creation_input_tokens.getOrElse(0L),
            cachedInputTokens = u.cache_read_input_tokens,
            outputTokens = u.output_tokens,
            reasoningOutputTokens = Absent,
            turns = 1
        )

    private def textOf(response: Response): String =
        response.content.collect { case c if c.`type` == "text" => c.text.getOrElse("") }.mkString("")

    private def callsOf(response: Response)(using Frame): Chunk[Call] =
        response.content.collect {
            case c if c.`type` == "tool_use" =>
                Call(CallId(c.id.getOrElse("")), c.name.getOrElse(""), Json.encode(c.input.getOrElse(Structure.Value.Record(Chunk.empty))))
        }.to(Chunk)

    private def fetch(config: Config, req: Request)(using
        Frame
    ): (Response, RawReply) < (LLM & Async & Abort[HttpException | AIGenException]) =
        config.apiKey match
            case Absent =>
                Abort.fail(AIMissingApiKeyException(config.modelName, config.provider.keyName))
            case Present(key) =>
                // Interleaved thinking whenever the request enables thinking, the same beta the Claude Code
                // backend sends. Without it the model self-limits below its budget (measured: 7407 of a 12000
                // budget on a real puzzle); with it the single turn spends the full budget before the result.
                val headers = Seq(
                    "content-type"      -> "application/json",
                    "x-api-key"         -> key.reveal,
                    "anthropic-version" -> "2023-06-01"
                ) ++ (if reasoningActive(config) then Seq("anthropic-beta" -> "interleaved-thinking-2025-05-14") else Seq.empty)
                val url = s"${config.apiUrl.stripSuffix("/")}/messages"
                HttpClient.withConfig(_.timeout(config.timeout)) {
                    Completion.post(config, url, Json.encode(req), headers)
                        .map { body =>
                            // The typed view drives the reply; the raw view keeps every block as sent, for the replay.
                            val decoded =
                                for
                                    typed <- Json.decode[Response](body)
                                    raw   <- Json.decode[RawReply](body)
                                yield (typed, raw)
                            Abort.get(decoded.mapFailure(e => HttpJsonDecodeException(e.getMessage, "POST", url)))
                        }
                }

    // Streams over SSE: one fragment per delta the endpoint sends, so the stream advances while
    // the model is still producing.
    def streamsIncrementally: Boolean = true

    def streamFragments(
        config: Config,
        context: Context,
        resultSchema: JsonSchema,
        resultTool: Chunk[Tool.internal.Info[?, ?, LLM]]
    )(using Frame): Stream[Completion.StreamElement, Async & Scope & Abort[AIStreamException]] < (LLM & Async & Abort[AIGenException]) =
        // A response-format request streams its result as text: the parser reads `text_delta` there.
        val textIsResult = structuredFormat(config, resultTool, Present(resultSchema)).nonEmpty
        Completion.sseFragments(
            config,
            streamRequest(config, context, resultSchema, resultTool),
            parseDelta(textIsResult),
            Present(config.effectiveMaxOutputTokens)
        )
    end streamFragments

    private[kyo] def streamRequest(
        config: Config,
        context: Context,
        resultSchema: JsonSchema,
        resultTool: Chunk[Tool.internal.Info[?, ?, LLM]]
    )(using Frame): Completion.StreamRequest < Abort[AIStreamException] =
        config.apiKey match
            case Absent =>
                // Fail typed like `fetch`: a missing key sends no HTTP request and surfaces as the typed
                // missing-key failure.
                Abort.fail(AIMissingApiKeyException(config.modelName, config.provider.keyName))
            case Present(key) =>
                val req = Request(context, config, resultTool, Present(resultSchema)).copy(stream = Present(true))
                // The same interleaved-thinking beta `fetch` sends, so the streaming path spends the
                // configured budget instead of self-limiting below it.
                val headers =
                    Seq(
                        "content-type"      -> "application/json",
                        "x-api-key"         -> key.reveal,
                        "anthropic-version" -> "2023-06-01"
                    ) ++ (if reasoningActive(config) then Seq("anthropic-beta" -> "interleaved-thinking-2025-05-14") else Seq.empty)
                Completion.StreamRequest(
                    s"${config.apiUrl.stripSuffix("/")}/messages",
                    headers,
                    Json.encode(req)
                )
    end streamRequest

    /** Parses one `/messages` SSE data line of a result-tool stream. Tool-call arguments arrive as
      * `content_block_delta` events whose `delta` is an `input_json_delta` carrying a `partial_json` fragment;
      * every other event type (`message_start`, `content_block_start`, `text_delta`, `message_delta`,
      * `message_stop`, `ping`) carries no tool-argument fragment. There is no `[DONE]` terminator; the stream
      * ends at `message_stop`.
      */
    private[kyo] def parseDeltaArguments(line: String)(using Frame): Result[String, Completion.Delta] =
        parseDelta(textIsResult = false)(line)

    /** Parses one SSE data line. With `textIsResult` (a response-format request) the result arrives as the
      * `text` of `text_delta` events instead, and those are the fragments; the rest reads as in
      * `parseDeltaArguments`.
      */
    private[kyo] def parseDelta(textIsResult: Boolean)(line: String)(using Frame): Result[String, Completion.Delta] =
        import internal.*
        Json.decode[StreamEvent](line) match
            case Result.Success(event) =>
                Result.Success(event.delta match
                    case Present(d) if !textIsResult && d.`type`.contains("input_json_delta") && d.partial_json.exists(_.nonEmpty) =>
                        Completion.Delta.Fragment(d.partial_json.getOrElse(""))
                    case Present(d) if textIsResult && d.`type`.contains("text_delta") && d.text.exists(_.nonEmpty) =>
                        Completion.Delta.Fragment(d.text.getOrElse(""))
                    case Present(d) if stopReason(d.stop_reason) == Completion.StopReason.MaxOutputTokens =>
                        Completion.Delta.OutputLimit
                    // The final message_delta of a declined request: the stream fails as `read` does.
                    case Present(d) if d.stop_reason.contains("refusal") =>
                        Completion.Delta.Refused(d.stop_details.flatMap(_.category), d.stop_details.flatMap(_.explanation))
                    case _ =>
                        // Usage arrives split: message_start embeds the input side, message_delta the final
                        // output count. Each side is emitted as a DISJOINT partial (the input partial zeroes
                        // output and carries the turn count; the output partial carries output alone), so the
                        // consumer's sum is exact regardless of what extra fields either event carries.
                        event.message.flatMap(_.usage).fold(
                            event.usage.flatMap(_.output_tokens).fold(Completion.Delta.Skip)(outputTokens =>
                                Completion.Delta.Usage(AIStats(0L, Absent, outputTokens, Absent, 0))
                            )
                        )(u =>
                            Completion.Delta.Usage(AIStats(
                                inputTokens = u.input_tokens.getOrElse(0L) +
                                    u.cache_read_input_tokens.getOrElse(0L) +
                                    u.cache_creation_input_tokens.getOrElse(0L),
                                cachedInputTokens = u.cache_read_input_tokens,
                                outputTokens = 0L,
                                reasoningOutputTokens = Absent,
                                turns = 1
                            ))
                        ))
            case _ =>
                Result.Failure(s"Not a parseable Anthropic streaming event: $line")
        end match
    end parseDelta

    /** The signed reasoning of a tool turn, kept so the next request can send it back.
      *
      * With extended thinking on, the Messages API refuses a request whose assistant turn with `tool_use`
      * does not carry the turn's `thinking` / `redacted_thinking` blocks back unchanged (the signature covers
      * them). The blocks are provider state, not transcript text: the reply's whole `content` array, as raw
      * values, rides the `providerExtra` of the turn's FIRST call, and the encoder sends that array back as
      * the assistant message's content. Kept only when the reply has a call and a reasoning block, so a turn
      * without reasoning stays exactly as before. Another wire's `providerExtra` does not match the key and
      * is ignored here.
      */
    private[completion] object Replay:

        val key = "anthropic_content"

        private val reasoningTypes = Set("thinking", "redacted_thinking")

        def typeOf(block: Structure.Value): Maybe[String] =
            field(block, "type").flatMap {
                case Structure.Value.Str(t) => Present(t)
                case _                      => Absent
            }

        private def field(value: Structure.Value, name: String): Maybe[Structure.Value] =
            value match
                case Structure.Value.Record(fields) => Maybe.fromOption(fields.collectFirst { case (`name`, v) => v })
                case _                              => Absent

        def isReasoning(block: Structure.Value): Boolean = typeOf(block).exists(reasoningTypes.contains)

        /** The first call carries the reply's raw content when that content holds a reasoning block. */
        def attach(calls: Chunk[Call], content: List[Structure.Value]): Chunk[Call] =
            calls.headMaybe match
                case Present(first) if content.exists(isReasoning) =>
                    val extra = Structure.Value.Record(Chunk(key -> Structure.Value.Sequence(Chunk.from(content))))
                    first.copy(providerExtra = Present(extra)) +: calls.drop(1)
                case _ => calls

        /** The raw content an assistant turn kept, read off its first call. */
        def kept(calls: Chunk[Call]): Maybe[List[Structure.Value]] =
            calls.headMaybe.flatMap(_.providerExtra).flatMap(field(_, key)).flatMap {
                case Structure.Value.Sequence(blocks) => Present(blocks.toList)
                case _                                => Absent
            }

        /** The `tool_use` ids of raw content, in order. */
        def toolUseIds(blocks: List[Structure.Value]): List[String] =
            blocks.filter(b => typeOf(b).contains("tool_use")).flatMap(b =>
                field(b, "id") match
                    case Present(Structure.Value.Str(id)) => List(id)
                    case _                                => Nil
            )

        /** The text of raw content, concatenated the way `read` builds the message text. */
        def textOf(blocks: List[Structure.Value]): String =
            blocks.filter(b => typeOf(b).contains("text")).map(b =>
                field(b, "text") match
                    case Present(Structure.Value.Str(t)) => t
                    case _                               => ""
            ).mkString("")

        /** The content blocks of an assistant turn.
          *
          * The kept content goes back verbatim when the turn still says what the reply said (same text, same
          * calls in order): a block rebuilt through the typed DTO would lose every field it does not name, and
          * the API refuses a modified block. A turn that was changed since keeps the reasoning blocks first,
          * unchanged, then the rebuilt text and `tool_use` blocks. A turn that kept nothing is rebuilt as before.
          */
        def blocks(content: String, calls: Chunk[Call], rebuilt: List[Structure.Value]): List[Structure.Value] =
            kept(calls) match
                case Present(raw) if toolUseIds(raw) == calls.map(_.id.id).toList && textOf(raw) == content => raw
                case Present(raw) => raw.filter(isReasoning) ++ rebuilt
                case Absent       => rebuilt
    end Replay

    private object internal:

        case class Content(
            `type`: String,
            text: Maybe[String] = Absent,
            id: Maybe[String] = Absent,
            name: Maybe[String] = Absent,
            input: Maybe[Structure.Value] = Absent,
            tool_use_id: Maybe[String] = Absent,
            content: Maybe[String] = Absent,
            source: Maybe[Source] = Absent,
            // A `document` block's name for the model.
            title: Maybe[String] = Absent,
            // A `tool_result` that reports a failure; sent only when set, so a plain result is unchanged.
            is_error: Maybe[Boolean] = Absent,
            // Extended-thinking reply blocks ({"type":"thinking","thinking":...,"signature":...}); decoded so
            // the reply parses, then ignored by `read` (the reasoning is not surfaced as a transcript message).
            thinking: Maybe[String] = Absent,
            signature: Maybe[String] = Absent,
            // The opaque payload of a `redacted_thinking` block.
            data: Maybe[String] = Absent
        ) derives Schema
        case class Source(`type`: String, media_type: String, data: String) derives Schema
        // Blocks are raw values so a kept assistant turn goes back byte for byte; the typed blocks are
        // lowered through `block`, which writes the same JSON `Content` always wrote.
        case class Message(role: String, content: List[Structure.Value]) derives Schema
        object Message:
            def typed(role: String, content: List[Content])(using Frame): Message = Message(role, content.map(block))

        def block(content: Content)(using Frame): Structure.Value = Structure.encode(content)
        // strict = true enables Anthropic structured outputs: token-level constrained decoding against the
        // input_schema. Strict mode requires the schema in all-required / additionalProperties:false form, so
        // input_schema is carried as a raw Structure.Value (the strict-transformed schema for the forced
        // result tool, or an advisory schema otherwise).
        case class ToolDefinition(
            name: String,
            description: Maybe[String],
            input_schema: Structure.Value,
            strict: Maybe[Boolean] = Absent
        ) derives Schema
        case class ToolChoice(`type`: String, name: Maybe[String] = Absent) derives Schema
        case class Thinking(`type`: String, budget_tokens: Maybe[Int] = Absent) derives Schema
        // The reply's depth on an adaptive entry that declares effort levels (`{"effort":"medium"}`), and the
        // response format of a structured-output request (`{"format":{"type":"json_schema","schema":…}}`).
        case class OutputConfig(effort: Maybe[String] = Absent, format: Maybe[OutputFormat] = Absent) derives Schema
        // The schema is the strict form (all-required, `additionalProperties: false`), carried raw like a strict
        // tool's `input_schema`.
        case class OutputFormat(`type`: String, schema: Structure.Value) derives Schema
        // The top-level, automatic form of prompt caching: the API places the breakpoint at the end of the
        // cacheable prefix itself, so no block carries its own.
        case class CacheControl(`type`: String = "ephemeral") derives Schema
        case class Request(
            model: String,
            messages: List[Message],
            system: Maybe[String],
            max_tokens: Int,
            temperature: Maybe[Double],
            tools: Maybe[List[ToolDefinition]] = Absent,
            tool_choice: Maybe[ToolChoice] = Absent,
            thinking: Maybe[Thinking] = Absent,
            output_config: Maybe[OutputConfig] = Absent,
            cache_control: Maybe[CacheControl] = Absent,
            stream: Maybe[Boolean] = Absent
        ) derives Schema
        case class Usage(
            input_tokens: Long,
            output_tokens: Long,
            cache_read_input_tokens: Maybe[Long] = Absent,
            cache_creation_input_tokens: Maybe[Long] = Absent
        ) derives Schema

        // Streaming SSE event DTOs. Fields are Maybe to tolerate the non-tool event types (message_start,
        // content_block_start, text_delta, message_delta, message_stop, ping).
        case class StreamDelta(
            `type`: Maybe[String] = Absent,
            partial_json: Maybe[String] = Absent,
            // The fragment of a `text_delta`: the result itself on a response-format stream.
            text: Maybe[String] = Absent,
            stop_reason: Maybe[String] = Absent,
            stop_details: Maybe[StopDetails] = Absent
        ) derives Schema
        // message_start embeds the message object whose usage carries the input side; message_delta
        // carries an event-level usage with the final output count. Both are decoded tolerantly.
        case class StreamMessage(usage: Maybe[StreamUsage] = Absent) derives Schema
        case class StreamUsage(
            input_tokens: Maybe[Long] = Absent,
            output_tokens: Maybe[Long] = Absent,
            cache_read_input_tokens: Maybe[Long] = Absent,
            cache_creation_input_tokens: Maybe[Long] = Absent
        ) derives Schema
        case class StreamEvent(
            `type`: Maybe[String] = Absent,
            delta: Maybe[StreamDelta] = Absent,
            message: Maybe[StreamMessage] = Absent,
            usage: Maybe[StreamUsage] = Absent
        ) derives Schema
        case class Response(
            id: String,
            content: List[Content],
            model: String,
            role: String,
            stop_reason: Maybe[String],
            stop_sequence: Maybe[String],
            usage: Maybe[Usage],
            stop_details: Maybe[StopDetails] = Absent
        ) derives Schema
        // Why a reply stopped where `stop_reason` alone does not say (a refusal's category and explanation).
        case class StopDetails(category: Maybe[String] = Absent, explanation: Maybe[String] = Absent) derives Schema
        // The same reply body, its content blocks undecoded.
        case class RawReply(content: List[Structure.Value]) derives Schema

        object Request:
            def apply(
                ctx: Context,
                config: Config,
                tools: Chunk[Tool.internal.Info[?, ?, LLM]],
                resultSchema: Maybe[JsonSchema]
            )(using Frame): Request =
                // The <system-reminder> wrapper, matching ClaudeCodeWire.turnInput: the harness-instruction
                // idiom Claude models are trained to honor. An invented marker reads as a prompt injection and
                // the model refuses it, which is why this wire keeps its own idiom over the OpenAI prefix.
                def systemReminder(content: String): String = s"<system-reminder>\n$content\n</system-reminder>"
                // The shared transform merges the leading system run into one message and converts later
                // system messages to reminder-wrapped user turns; the impl lifts that merged leading message
                // into `system` and maps the rest. Pull the system prompt off ONLY when the conversation
                // starts with it: dropping the first message unconditionally discarded an opening user turn.
                val fitted =
                    Completion.fitSystemMessages(
                        config,
                        ctx.messages,
                        content => UserMessage(systemReminder(content), Absent)
                    )
                val (system, body) =
                    fitted.headMaybe match
                        case Present(SystemMessage(c)) => (Present(c), fitted.drop(1))
                        case _                         => (Absent, fitted)
                val mapped =
                    body.map {
                        // The document comes first, then the text, then the image: the model reads the
                        // question after the document it is about.
                        case UserMessage(content, image, document) =>
                            Message.typed(
                                Role.User.name,
                                document.toList.map(d =>
                                    Content("document", source = Present(Source("base64", d.mediaType, d.base64)), title = d.title)
                                ) ++ List(Content("text", text = Present(content))) ++ image.toList.map(i =>
                                    Content("image", source = Present(Source("base64", i.mediaType, i.base64)))
                                )
                            )
                        case AssistantMessage(content, calls) =>
                            val rebuilt =
                                List(Content("text", text = Present(content))).filter(_.text.exists(_.nonEmpty))
                                    ++ calls.map(call =>
                                        Content(
                                            "tool_use",
                                            id = Present(call.id.id),
                                            name = Present(call.function),
                                            input = Json.decode[Structure.Value](call.arguments).toMaybe
                                        )
                                    ).toList
                            Message(Role.Assistant.name, Replay.blocks(content, calls, rebuilt.map(block)))
                        case ToolMessage(callId, content, isError) =>
                            Message.typed(
                                Role.User.name,
                                List(Content(
                                    "tool_result",
                                    tool_use_id = Present(callId.id),
                                    content = Present(content),
                                    is_error = Maybe.when(isError)(true)
                                ))
                            )
                        case SystemMessage(content) =>
                            // Residual only: the transform converts every non-leading system message, so this
                            // fires just for a system message not at the start (no leading system prompt to lift).
                            Message.typed(Role.User.name, List(Content("text", text = Present(systemReminder(content)))))
                    }.toList
                        // An assistant turn with nothing to send (a reply that held reasoning only) is left out:
                        // the API refuses an empty content list, and reasoning outside a tool turn needs no replay.
                        .filter(_.content.nonEmpty)
                // Anthropic rejects consecutive same-role messages, so merge adjacent ones (e.g. the separate user
                // messages from parallel tool results) by concatenating their content blocks into one message.
                val messages =
                    mapped.foldLeft(List.empty[Message]) {
                        case (prev :: rest, msg) if prev.role == msg.role => prev.copy(content = prev.content ++ msg.content) :: rest
                        case (acc, msg)                                   => msg :: acc
                    }.reverse
                val active = reasoningActive(config)
                // The response format replaces the result tool: a request that asks for one offers no tool at all
                // and forces nothing, whatever the entry's forced-choice rule.
                val format   = structuredFormat(config, tools, resultSchema)
                val toolDefs =
                    if tools.isEmpty || format.nonEmpty then Absent
                    else
                        Present(tools.map { t =>
                            val desc = Maybe.when(t.description.nonEmpty)(t.description)
                            if t.name == Completion.resultToolName then
                                val raw = resultSchema.getOrElse(t.wireInputSchema)
                                if active then
                                    // Extended thinking is incompatible with strict grammar-constrained decoding:
                                    // the combination slows a call from ~3s to ~30s+ (the constrained decoder
                                    // fights the thinking pass). So the schema is advisory here with every property
                                    // required, the same require-all shape the Claude Code MCP result tool
                                    // advertises; the eval loop's validate-and-repair covers a non-conforming reply.
                                    ToolDefinition(t.name, desc, Structure.encode(StrictSchema.requireAll(raw)))
                                else
                                    // No thinking: enforce the forced result tool with structured outputs (strict = true).
                                    // If the schema cannot be made strict-compatible, fall back to the advisory schema.
                                    StrictSchema.result(raw, allowMaps = false) match
                                        case Result.Success(strictValue) => ToolDefinition(t.name, desc, strictValue, Present(true))
                                        case _                           => ToolDefinition(t.name, desc, Structure.encode(raw))
                                end if
                            else
                                ToolDefinition(t.name, desc, Structure.encode(t.wireInputSchema))
                            end if
                        }.toList)
                // Reasoning happens before the answer, the native-API analog of the Claude Code full
                // reasoning turn. The ACTIVATION field below makes the request incompatible with a forced
                // tool, so no tool_choice is sent (the API defaults to auto, the same absent-auto the Claude
                // Code CLI carries) and the model calls the result tool itself; the eval loop's force-result
                // repair covers a reply that skips it. Temperature must also be unset while reasoning.
                //
                // The shape follows the entry's declared encoding: a token budget rides the bounded form, a
                // self-sized entry the adaptive form. The encodings this wire has no field for send no
                // activation, so their turns stay forced. Off is the entry's own statement of it.
                val thinking =
                    if !active then off(config)
                    else
                        config.modelReasoning match
                            case Config.ReasoningEncoding.TokenBudget =>
                                config.resolvedAmount match
                                    case Present(Config.Amount.Budget(tokens)) => Present(Thinking("enabled", Present(tokens)))
                                    // Unreachable while resolution guarantees a budget on this encoding, written
                                    // to stay harmless if that changes: the adaptive shape is the one a
                                    // budget-taking wire refuses, so it defaults to a budget rather than adaptive.
                                    case _ => Present(Thinking("enabled", Present(Config.defaultReasoningBudget)))
                            case Config.ReasoningEncoding.Adaptive => Present(Thinking("adaptive"))
                            case _                                 =>
                                // This wire has no field for the remaining encodings. Off is expressed by
                                // omission here, so sending nothing is also how "cannot state it" reads.
                                Maybe.empty[Thinking]
                // Same rule as the OpenAI family: unforced iff the request is reasoning-active AND this entry
                // declares its wire refuses the pair. "Active" is derived from the request, not the thinking
                // field: reading activity directly closes the hole a Managed-style entry would open (thinking
                // empty yet reasoning on) rather than forcing a request it reasons on, and an off field
                // (`disabled`) is present yet inactive. An entry whose wire refuses forcing in every state
                // (`Refused`) never forces: the result tool is offered and the eval loop's repair covers a skip.
                val toolChoice =
                    if format.nonEmpty || !config.forcedToolChoice.forces(active) then Maybe.empty[ToolChoice]
                    else
                        tools.headMaybe match
                            case Present(tool) if tools.size == 1 && tool.name == Completion.resultToolName =>
                                Present(ToolChoice("tool", Present(Completion.resultToolName)))
                            case Present(_) => Present(ToolChoice("any"))
                            case Absent     => Absent
                // The system field carries only the conversation's leading system message. The result contract
                // (envelope schema and description) rides the result tool definition: grammar-enforced on the
                // non-thinking branch (strict above), advisory require-all on the thinking branch. No envelope
                // restatement is appended: the tool definition already carries the full contract, and an
                // appended "answer only the final user message" makes the model discount earlier tool results
                // it must copy from on a forced result turn.
                // A configured temperature reaches the wire only with thinking off (Anthropic requires
                // temperature 1 with thinking) and only when the entry declares the model accepts the parameter.
                val temperature =
                    if active || !config.modelAcceptsTemperature then Absent
                    else config.temperature
                // Thinking tokens count toward max_tokens, so max_tokens MUST exceed the thinking budget (with
                // output room) or the request is refused. Config.effectiveMaxOutputTokens sizes it from the
                // entry's declared reasoning kind and output maximum.
                // Effort rides only where the entry is adaptive and declares its levels, on and off alike: it
                // is the depth of the whole reply, not an activation.
                // The response format rides the same object, after the effort.
                val outputFormat = format.map(OutputFormat("json_schema", _))
                val outputConfig =
                    Maybe.when(config.resolvedEffort.nonEmpty || outputFormat.nonEmpty)(
                        OutputConfig(config.resolvedEffort, outputFormat)
                    )
                // The cache request. It pays only while each round's body begins with the previous round's
                // `system`, `tools` and `messages`: everything above is a function of the context and the
                // config alone (tools in the caller's order, adjacent messages merged the same way, the same
                // reminder wrapper), so a round that appends to the context appends to the body.
                val cacheControl = Maybe.when(config.promptCaching)(CacheControl())
                Request(
                    config.modelName,
                    messages,
                    system,
                    config.effectiveMaxOutputTokens,
                    temperature,
                    toolDefs,
                    toolChoice,
                    thinking,
                    outputConfig,
                    cacheControl
                )
            end apply

            /** "Do not reason", as the entry states it on this wire. An entry that does not reason sends
              * nothing: the state already holds.
              */
            private def off(config: Config): Maybe[Thinking] =
                if config.modelReasoning == Config.ReasoningEncoding.Unavailable then Absent
                else
                    config.reasoningOff match
                        case Config.ReasoningOff.ThinkingDisabled => Present(Thinking("disabled"))
                        // Absence is off on this entry.
                        case Config.ReasoningOff.Omit => Absent
                        // Other wires' encodings: this wire has no field for them, so nothing rides.
                        case Config.ReasoningOff.Level(_) | Config.ReasoningOff.EnvSwitch | Config.ReasoningOff.CannotDisable(_) =>
                            Absent
                        // Unreached: such an entry is always reasoning-active.
                        case Config.ReasoningOff.CannotSwitchOff => Absent
        end Request

    end internal
end AnthropicCompletion
