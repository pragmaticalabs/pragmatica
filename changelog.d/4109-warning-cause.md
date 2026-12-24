### Fixed (2026-12-24 — #4109: an operator warning's event carried a failure's text)
- **`GET /api/events` could serve a throwable's message and stack trace** through operator warnings, which formatted one string for both the node log and the event.
- The warning sink now renders the two separately: the log keeps the cause's full `message()`, the event carries `clientMessage()`. Stored failure text that a warning replays is recorded in client form, and a delivery-pass escape names the throwable's type only. Message templates and `[code]` prefixes are unchanged `[verified: aether/node/src/test/java/org/pragmatica/aether/api/routes/EventsFilterRouteTest.java]`.
- **Changed for operators:** a warning raised for a thrown failure now reads `Internal error` in the event; look in the node log for the text.
- `CauseClientTextGuardTest` refuses a site that passes a failure's text to the sink as a string `[mechanism: source scan of every sink call]`.
