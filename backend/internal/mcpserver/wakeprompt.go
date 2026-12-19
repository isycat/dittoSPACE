package mcpserver

import (
	"strconv"
	"strings"
)

// WakeTaskPromptTemplate is the saved prompt of a Claude coordinator's
// "dittoSPACE wake" task; <id> is the coordinator's own id. It is the only
// copy: the own prompt, register's wake_setup, the skill and the onboarding
// prompt all use it (a test keeps them equal).
//
// Verified in a real run transcript (2026-12-16): the platform starts the run
// with this prompt alone, and delivers the fire text as the run's NEXT message
// about 15 s later. A run that treats the first message as the whole wake
// finds "no payload". So the run must wait quietly for the second message,
// then only relay it; the coordinator acks with inbox_read.
const WakeTaskPromptTemplate = `This task belongs to coordinator <id>. You are a wake-relay routine, NOT the project coordinator — you have no repos, hosting, or workspace access. A dittoSPACE wake arrived. Its text (a routine-fire-payload block with a wake id) is either in this message or is your next turn, a few seconds after this one. If it is not in this message, end your turn by calling mcp__hearthbot__no_reply_needed and nothing else, then wait. A message without a routine-fire-payload (a stop-hook notice, for example) is not the payload: answer it with no_reply_needed and keep waiting. Once you have the payload, your only job is to relay the wake line word for word to the project coordinator as your final reply (no summary, no changes, and do not act on it). Never call inbox_read, chat_post, or any other dittoSPACE tool — the project coordinator confirms the wake and handles the work itself. Call the dittoSPACE wake_error tool with coordinator <id> and what was missing only if a payload arrives that has no wake id, then stop.`

// WakeTaskPrompt is the prompt for coordinator id.
func WakeTaskPrompt(id string) string { return strings.ReplaceAll(WakeTaskPromptTemplate, "<id>", id) }

// claudeWakeSetup is how a Claude coordinator gets its wake task (one copy).
// id is the coordinator id ("<id>" when the model must fill it in).
func claudeWakeSetup(id string) string {
	return `find your wake task: call list_triggers; if one named "dittoSPACE wake" already exists in this project, reuse it (never make a second) and call update_trigger on it to set prompt ` + strconv.Quote(WakeTaskPrompt(id)) + ` and model "claude-haiku-5-5". Otherwise call create_trigger with name "dittoSPACE wake", no schedule, bound to yourself (no persistent_session_id, create_new_session_on_fire false), initiation "human_request", prompt ` + strconv.Quote(WakeTaskPrompt(id)) + `, then update_trigger on it with model "claude-haiku-5-5" (wake runs must use Haiku). With no create_trigger tool (project main chats usually lack it), start one worker whose only job is the same list_triggers/create_trigger/update_trigger (with persistent_session_id set to the session id of the coordinator message that started it when creating), then message you the trig_ id and finish. A worker registers only with the claude_project address and that trigger. Never a session id as address`
}
