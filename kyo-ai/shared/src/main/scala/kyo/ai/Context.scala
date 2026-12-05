package kyo.ai

import Context.*
import kyo.*

/** The conversation history for an LLM interaction: an ordered, immutable sequence of typed messages.
  *
  * `Context` IS the conversation. Each builder appends a typed `Message` and returns a new `Context`.
  * Builders log-and-skip degenerate inputs (blank content, a user message with neither content nor
  * image nor document, an assistant message with neither content nor calls). `Role` carries the exact lowercase
  * wire-strings providers require (`system`/`user`/`assistant`/`tool`), surfaced via `role.name`.
  *
  * `merge` is prefix-aware: it appends only the argument's non-common suffix, so merging an accumulated
  * context with a derived one never duplicates shared history. `Context`, `Role`, `CallId`, and
  * `Message` all `derives CanEqual` so the equality-based merge and context-repair logic compile under
  * strict equality.
  *
  * @param messages
  *   the ordered conversation messages
  */
case class Context(messages: Chunk[Message]) derives CanEqual, Schema:

    /** Appends a message unconditionally. */
    def add(msg: Message): Context =
        Context(messages.append(msg))

    /** Appends a system message, skipping blank content. */
    def systemMessage(content: String): Context =
        if content.isBlank then this
        else add(SystemMessage(content))

    /** Appends a user message, skipping when the content is blank and neither an image nor a document is present. */
    def userMessage(content: String, image: Maybe[Image] = Absent, document: Maybe[Document] = Absent): Context =
        if content.isBlank && image.isEmpty && document.isEmpty then this
        else add(UserMessage(content, image, document))

    /** Appends an assistant message, skipping when both content is blank and there are no calls. */
    def assistantMessage(content: String, calls: Chunk[Call] = Chunk.empty): Context =
        if content.isBlank && calls.isEmpty then this
        else add(AssistantMessage(content, calls))

    /** Appends a tool-result message; `isError` states that the tool failed and `content` says how. */
    def toolMessage(callId: CallId, content: String, isError: Boolean = false): Context =
        add(ToolMessage(callId, content, isError))

    /** Whether the conversation has no messages. */
    def isEmpty: Boolean = messages.isEmpty

    /** Prefix-aware merge: appends only the argument's non-common suffix, never duplicating shared history. */
    def merge(that: Context): Context =
        val commonPrefix = messages.zip(that.messages).takeWhile((a, b) => a == b).size
        Context(messages.concat(that.messages.drop(commonPrefix)))

end Context

object Context:

    /** The empty conversation. */
    val empty: Context = Context(Chunk.empty)

    /** A message role carrying its exact lowercase provider wire-string. */
    enum Role(val name: String) derives CanEqual:
        case System    extends Role("system")
        case User      extends Role("user")
        case Assistant extends Role("assistant")
        case Tool      extends Role("tool")
    end Role

    /** The provider-assigned identifier of a tool call. */
    case class CallId(id: String) derives CanEqual, Schema

    /** A tool call the model asked for.
      *
      * `providerExtra` carries whatever the endpoint attached to the call and expects back verbatim on
      * later turns. Opaque on purpose: one endpoint refuses the next request unless the token it issued
      * with a call is returned with it, and the refusal names an internal field, not the tool. Nothing
      * reads the contents, so it is preserved, not interpreted.
      */
    case class Call(
        id: CallId,
        function: String,
        arguments: String,
        providerExtra: Maybe[Structure.Value] = Absent
    ) derives Schema

    /** A conversation message, tagged with its role. */
    sealed trait Message(val role: Role) derives CanEqual, Schema:
        def content: String

    /** A system instruction message. */
    case class SystemMessage(content: String) extends Message(Role.System)

    /** A user message, optionally carrying an image for vision models and a document (a PDF) for an entry
      * that reads documents.
      */
    case class UserMessage(content: String, image: Maybe[Image], document: Maybe[Document] = Absent) extends Message(Role.User)

    /** An assistant reply, optionally carrying tool calls. */
    case class AssistantMessage(content: String, calls: Chunk[Call] = Chunk.empty) extends Message(Role.Assistant)

    /** A tool-result message answering a prior call. `isError` is set where the tool failed, so a wire that has
      * the field tells the model the content is a failure, not the tool's output.
      */
    case class ToolMessage(callId: CallId, content: String, isError: Boolean = false) extends Message(Role.Tool)

end Context
