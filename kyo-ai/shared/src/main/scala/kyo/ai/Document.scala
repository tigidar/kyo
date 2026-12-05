package kyo.ai

import kyo.*

/** A base64 document carrier for a user message, the PDF a model reads alongside the text.
  *
  * Like [[Image]] it is a transport carrier: it does not decode or validate the payload. `mediaType` is the
  * payload's type (`application/pdf` by default) and `title` the name the model is shown for it. Only an
  * entry that declares it reads documents (`Config.modelAcceptsDocuments`) is sent one; any other entry
  * fails the request before it is sent.
  */
final case class Document(base64: String, mediaType: String = "application/pdf", title: Maybe[String] = Absent)
    derives CanEqual, Schema
