// The page. It does three things: draw what has been said, post what you type, and listen.
//
// A message is accepted at once (202, empty body) and answered later: the agent works on its own
// threads, and what it does arrives on the stream as events, each naming its turn: the words and
// the thinking as the model writes them, the tools it calls, whether each call failed. An event of
// a call has the call's id and its tool's name; a model may use an id twice in a turn. An event
// carries no more than that. What was said, how a turn ended and what is waiting for a person are
// read from the server's state: each time the stream opens, when a turn starts or ends, and when a
// call asks for approval or is over. A message sent while the agent is still working is accepted
// too; the agent is given everything that arrived meanwhile together, as one message.
//
// The listening is the part worth reading. The stream is NOT the response to the message you
// sent -- it is a standing subscription to one agent, held for as long as the tab is. A turn
// started in this tab is narrated to every tab.
//
// The page subscribes FIRST and reads the state every time the stream opens. A stream opened with
// no event id starts from now and replays nothing; a connection the browser restores after it has
// heard an event hands that event's id back, and the server replays everything after it. So each
// open is one of two things. With a replay, the screen is still right as far as it goes and the
// replay carries on from there. Without one, events may have been missed, so the page takes what
// it shows of every turn it has not seen end from the state, and joins the turn in progress in
// the middle. A stream the server refused (anything but an event stream) is closed for good by the
// browser, so the page opens a new one, which replays nothing. Everything the stream and those
// reads draw runs on one chain, in order.
//
// Every line on screen is tagged with its turn, except a line typed that no turn has taken up yet
// and a notice the page writes itself; its note on a decision is tagged with the card's turn. A
// turn the page did not watch from its start is drawn whole from the state when it ends, in place
// of whatever the page showed of it but its notes on decisions.
//
// An answer keeps the text the agent wrote, its Markdown source, in its data-source attribute. It
// is drawn from that text by markdown-it as it streams and when its turn is drawn again from the
// state, and the copy button copies that text. Everything else on screen is plain text.

const log = document.getElementById("log");
const approvalsSection = document.getElementById("approvals");
const form = document.getElementById("send-form");
const attachButton = document.getElementById("attach");
const fileInput = document.getElementById("files");
const attachedList = document.getElementById("attached");
const attachNote = document.getElementById("attach-note");
const textInput = document.getElementById("text");
const working = document.getElementById("working");
const typing = document.getElementById("typing");
const typingClock = document.getElementById("typing-clock");
const themeButton = document.getElementById("theme");
const newChatButton = document.getElementById("new-chat");
const confirmNew = document.getElementById("confirm-new");
const greeting = document.getElementById("greeting");
const jumpButton = document.getElementById("jump");

// The model's text is not trusted. markdown-it, loaded before this script, draws it with raw HTML
// off, so a tag in the text is shown as text, and its link check refuses javascript:, vbscript:,
// file: and most data: targets. Images are off, so an answer cannot make the browser fetch
// anything. Links open in a new tab. Null when the library did not load: answers are then plain
// text.
const markdown = makeMarkdown();

function makeMarkdown() {
  if (typeof window.markdownit !== "function") return null;
  const md = window.markdownit({ html: false, linkify: true, breaks: true, highlight: colour });
  md.disable("image");
  // Only a target written with its scheme is a link. Guessing would turn a file name such as
  // README.md or main.py into a link to a domain nobody chose.
  md.linkify.set({ fuzzyLink: false, fuzzyEmail: false });
  const openLink =
    md.renderer.rules.link_open ??
    ((tokens, index, options, env, self) => self.renderToken(tokens, index, options));
  md.renderer.rules.link_open = (tokens, index, options, env, self) => {
    tokens[index].attrSet("target", "_blank");
    tokens[index].attrSet("rel", "noopener noreferrer");
    return openLink(tokens, index, options, env, self);
  };
  // A fenced code block shows its language, escaped by the library, as a small label.
  const fence = md.renderer.rules.fence;
  md.renderer.rules.fence = (tokens, index, options, env, self) => {
    const language = tokens[index].info.trim().split(/\s+/)[0];
    const label =
      language === "" ? "" : `<span class="code-language">${md.utils.escapeHtml(language)}</span>`;
    return `<div class="code-block">${label}${fence(tokens, index, options, env, self)}</div>`;
  };
  return md;
}

// Colours a fenced code block whose language highlight.js knows. Its output is the code, escaped,
// in spans that name each token's kind. Anything else -- no language, an unknown one, the library
// not loaded -- returns nothing, and markdown-it then escapes the code itself.
function colour(code, language) {
  const hljs = window.hljs;
  if (!hljs || !language || !hljs.getLanguage(language)) return "";
  return hljs.highlight(code, { language, ignoreIllegals: true }).value;
}

// Draws an answer's source into its element. This is the one place the page sets HTML, and it is
// only ever markdown-it's rendering, with raw HTML off.
function renderAnswer(source, into) {
  if (markdown === null) {
    into.textContent = source;
    into.style.whiteSpace = "pre-wrap";
  } else {
    into.innerHTML = markdown.render(source);
  }
}

// Every event of a turn. The page listens for all of them, including one it draws nothing for,
// because the browser keeps the id of any event it receives and a reconnect then replays: the page
// must know when that will happen.
const EVENT_NAMES = [
  "turn-started",
  "model-called",
  "text-delta",
  "thinking-delta",
  "tool-call-requested",
  "approval-requested",
  "tool-call-completed",
  "subagent-event",
  "turn-ended",
];

// The id goes into the addresses the page calls, and it comes from the address bar or from what the
// browser kept: anything but a UUID is not taken.
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
let agentId =
  [location.hash.slice(1), localStorage.getItem("agentId")].find((id) => UUID.test(id)) ??
  crypto.randomUUID();
let events = null;
// Every draw runs on this one chain, in the order the events arrived, so a slow read for one
// turn's answer cannot land after the next turn's first words.
let chain = Promise.resolve();
// Bumped whenever the page moves to another conversation, so work for the old one draws nothing
// into the new one.
let generation = 0;
// The turns whose ending is on screen.
let drawnTurns = new Set();
// The lines this page typed that are not yet part of any turn on screen, oldest first.
let pendingTyped = [];
// While Up and Down are bringing back earlier messages: what they are, newest first, which one is in
// the box (-1 for none yet), and the draft that was there before. Null otherwise.
let recall = null;
// Whether the view stays at the bottom as content arrives: true while the person is at, or within
// a few pixels of, the bottom of the conversation.
let following = true;
// When the page first saw the agent busy, and the interval that redraws the clock; null while idle.
let workingSince = null;
let workingClock = null;
// The interval that counts the approval cards down, while any card is on screen.
let ticking = null;
// Where the conversation was scrolled to when the page last looked, to tell the person scrolling
// up from the page's own layout moving under them.
let lastScrollTop = 0;
// The answers waiting to be drawn again from their source at the next frame.
let toDraw = new Set();
// How many seconds each turn the page watched from its start worked before its answer was being
// written, for its steps block's heading.
let turnSeconds = new Map();
// The turns whose steps block the person opened, and in each the request line of the chip that is
// open, so a block drawn again as the turn goes on stays as the person left it.
let openSteps = new Set();
let openChips = new Map();
// The turns whose steps block is waiting to be drawn again at the next frame.
let stepsToDraw = new Set();
// The turn being narrated, and what the page has drawn of it so far: whether it saw the turn
// start (and so every event of it since) and when, whether the current model call streamed its
// words, the bubble those words go into, and the thinking line. Reset in one place, follow().
let live = null;
follow(null);

// Starts following a turn, or none, with nothing of it drawn live yet. A bubble the turn was still
// writing is complete now.
function follow(turn, watched = false) {
  if (live !== null && live.bubble !== null) finishAnswer(live.bubble);
  live = { turn, watched, startedAt: Date.now(), streamed: false, bubble: null, thinking: null };
  drawTyping();
}

// The turn the live events belong to, once an event names it. Lines drawn before the page knew
// the turn are tagged with it now. A turn the page did not see start was joined in the middle.
function claim(turn) {
  if (live.turn === turn) return;
  if (live.turn !== null) follow(null);
  live.turn = turn;
  for (const line of [live.bubble, live.thinking]) if (line) line.dataset.turn = String(turn);
}

function queue(work) {
  const mine = generation;
  chain = chain
    .then(() => (mine === generation ? work() : undefined))
    .catch((error) => {
      if (mine === generation) console.error(error);
    });
}

function useAgent(id) {
  agentId = id;
  location.hash = id;
  localStorage.setItem("agentId", id);
}

// Shows whether the agent is in a turn. The input is never disabled: a message sent now is
// accepted. When the agent is waiting on a card, the line says it is waiting for the person.
// Says whether the agent is working. The working line carries the words, for a screen reader and,
// while a card waits, for everyone. What a person sees while the agent works is the typing bubble
// at the foot of the conversation, where the answer will come: three humps on the water and a
// clock that counts from when the page first saw the agent busy.
function setWorking(isWorking) {
  working.hidden = !isWorking;
  if (isWorking && workingSince === null) {
    workingSince = Date.now();
    tickWorking();
    workingClock = setInterval(tickWorking, 1000);
  } else if (!isWorking && workingSince !== null) {
    clearInterval(workingClock);
    workingSince = null;
    typingClock.textContent = "";
  }
  drawTyping();
}

function tickWorking() {
  typingClock.textContent = clockText(Math.floor((Date.now() - workingSince) / 1000));
}

// Seconds as the page shows a length of time: "9s" under a minute, "1:05" from one.
function clockText(seconds) {
  const minutes = Math.floor(seconds / 60);
  return minutes === 0 ? `${seconds}s` : `${minutes}:${String(seconds % 60).padStart(2, "0")}`;
}

// The typing bubble is the reply before it has words. It shows while the agent works, until the
// answer's first words arrive and take its place, and again when the agent goes back to work
// after them. It does not show while a card waits: waiting for a person is not typing, and the
// card has a clock of its own.
function drawTyping() {
  const writing = live !== null && live.bubble !== null;
  typing.hidden = working.hidden || working.dataset.waiting === "yes" || writing;
  keepView();
}

// While a card waits the agent is not working, it is waiting: the line says so and rests.
function waitingFor(cards) {
  working.textContent = cards.length > 0 ? "waiting for you…" : "working…";
  working.dataset.waiting = cards.length > 0 ? "yes" : "";
  drawTyping();
}

// A line of the conversation. An answer is drawn from its source text and has a copy button; one
// still streaming gets its button when it is complete.
function makeLine(role, text, turn, streaming = false) {
  const div = document.createElement("div");
  div.className = "line " + role;
  if (role === "assistant") {
    div.dataset.source = text;
    const answer = document.createElement("div");
    answer.className = "answer";
    div.appendChild(answer);
    renderAnswer(text, answer);
    if (!streaming) addCopyButton(div);
  } else {
    div.textContent = text;
  }
  if (turn !== null && turn !== undefined) div.dataset.turn = String(turn);
  return div;
}

// Draws a line at the end of the log, tagged with its turn, or with none.
function appendLine(role, text, turn, streaming = false) {
  const div = makeLine(role, text, turn, streaming);
  log.appendChild(div);
  keepView();
  return div;
}

// Draws an answer again from its source, in its own bubble only.
function drawAnswerText(line) {
  toDraw.delete(line);
  renderAnswer(line.dataset.source, line.children[0]);
}

// A streaming answer is drawn again at most once a frame, however many pieces arrive in it.
function drawSoon(line) {
  if (toDraw.has(line)) return;
  toDraw.add(line);
  requestAnimationFrame(() => {
    if (!toDraw.has(line)) return;
    drawAnswerText(line);
    keepView();
  });
}

// A streamed answer is complete: drawn from all of its source, and given its copy button. While it
// streams it holds only its drawing.
function finishAnswer(line) {
  if (line.querySelector(".copy") !== null) return;
  drawAnswerText(line);
  addCopyButton(line);
}

// The tool calls are chips. A tool line in the log is the record: a request ("🔧 name") or, for
// one that is not, the outcome of a request. Each of the two, and a note on a decision, carries the
// call's id. The lines are kept but not drawn; what is drawn, in the turn's steps block, is a row of
// chips, one per request, in the order they were asked, each with a check when its call is done and
// a cross when it failed or was denied. A chip opens to show the request's line, the person's answer
// to its card, and its outcome.
function isRequest(line) {
  return line.classList.contains("tool") && line.textContent.startsWith("🔧 ");
}

function requestName(line) {
  return line.textContent.slice(2).split(":")[0].trim();
}

// Groups a run of lines into calls: each request with the lines that answer it. An outcome ("name
// done" or "name failed" in the page's own words, or the tool's result as the story has it) answers
// the request with its call id, and a note on a decision the request with its call id and its
// tool's name: in each case the earliest that has none, since a model may use an id again later in
// a turn.
function callsAmong(lines) {
  const calls = [];
  for (const line of lines) {
    if (isRequest(line)) {
      const id = line.dataset.call;
      calls.push({ id, name: requestName(line), request: line, note: null, outcome: null });
      continue;
    }
    const isNote = line.classList.contains("system") && line.dataset.tool !== undefined;
    if (!isNote && !line.classList.contains("tool")) continue;
    const part = isNote ? "note" : "outcome";
    const asked = calls.find(
      (call) =>
        call.id === line.dataset.call &&
        (!isNote || call.name === line.dataset.tool) &&
        call[part] === null,
    );
    if (asked !== undefined) asked[part] = line;
  }
  return calls;
}

// A call failed when the page said so ("name failed") or when the result, as the story keeps it,
// says so ("failed: …", "denied: …").
function resultOf(call) {
  if (call.outcome === null) return "";
  const text = call.outcome.textContent;
  const bad =
    text === call.name + " failed" || text.startsWith("failed:") || text.startsWith("denied:");
  return bad ? "failed" : "done";
}

function makeChip(call) {
  const chip = document.createElement("button");
  chip.type = "button";
  chip.className = "chip";
  chip.textContent = call.name;
  chip.dataset.result = resultOf(call);
  // The outcome reads on hover, so a cross explains itself without a click.
  chip.title = call.outcome === null ? "in progress" : call.outcome.textContent;
  chip.call = call;
  return chip;
}

// Draws a row of chips for the calls into an element, with one open call's lines under the row.
// Which call is open is told to `remember`, so the row can be drawn again the same way.
function drawChips(into, calls, open = null, remember = () => {}) {
  into.replaceChildren();
  for (const call of calls) {
    const chip = makeChip(call);
    if (call === open) chip.dataset.open = "yes";
    chip.addEventListener("click", () => {
      const next = open === call ? null : call;
      remember(next);
      drawChips(into, calls, next, remember);
    });
    into.appendChild(chip);
  }
  if (open !== null) {
    const detail = document.createElement("div");
    detail.className = "chip-detail";
    for (const line of [open.request, open.note, open.outcome]) {
      if (line === null) continue;
      const row = document.createElement("div");
      row.textContent = line.textContent;
      detail.appendChild(row);
    }
    into.appendChild(detail);
  }
  keepView();
}

// The steps block. What a turn did on the way to its answer -- the model's thinking, what it said
// before calling a tool, and the calls -- is one quiet block per turn, above the turn's answer, so
// the answer is the only bubble that reads as one. The lines it is drawn from stay in the log as
// the record, not drawn themselves, as the tool lines always were.
//
// What the model said is commentary when the turn called a tool after it: words that end in a call
// are on the way to the answer. A turn's last words with no call after them are its answer. Live,
// words stream into a bubble before the page can know which they are; a request that follows them
// makes them commentary, and they move into the block.
//
// The block is closed unless the person opens it. While the turn is in progress and no answer is
// being written, a closed block shows the last few lines of what the model is thinking, or last
// said, fading at the top. Its heading says how long a turn the page watched took and how many
// tools it called. Thinking is narrated live and the story does not keep it, so a turn drawn from
// the state shows what it said and the calls it made.
function isWork(line, at, lastRequest) {
  if (line.classList.contains("thinking") || line.classList.contains("tool")) return true;
  if (line.classList.contains("system")) return line.dataset.tool !== undefined;
  return line.classList.contains("assistant") && at < lastRequest;
}

function drawSteps(turn) {
  if (turn === null) return;
  stepsToDraw.delete(turn);
  const lines = linesOf(turn);
  const lastRequest = lines.findLastIndex(isRequest);
  const work = lines.filter((line, at) => isWork(line, at, lastRequest));
  for (const line of lines) {
    if (line.classList.contains("assistant")) {
      line.classList.toggle("commentary", work.includes(line));
    }
  }
  let steps = log.querySelector(`[data-steps-of="${turn}"]`);
  if (work.length === 0) {
    if (steps !== null) steps.remove();
    keepView();
    return;
  }
  if (steps === null) steps = makeSteps(turn);
  if (steps.nextSibling !== work[0]) log.insertBefore(steps, work[0]);
  fillSteps(steps, turn, work);
  keepView();
}

// A thinking line streams in many small pieces; its block is drawn again at most once a frame.
function stepsSoon(turn) {
  if (turn === null || stepsToDraw.has(turn)) return;
  stepsToDraw.add(turn);
  requestAnimationFrame(() => {
    if (stepsToDraw.has(turn)) drawSteps(turn);
  });
}

function makeSteps(turn) {
  const steps = document.createElement("div");
  steps.className = "steps";
  steps.dataset.stepsOf = String(turn);
  const head = document.createElement("button");
  head.type = "button";
  head.className = "steps-head";
  head.addEventListener("click", () => {
    const opening = !openSteps.has(turn);
    if (opening) openSteps.add(turn);
    else openSteps.delete(turn);
    drawSteps(turn);
    // Opened by a click, the body comes in once; drawn again as the turn goes on, it does not.
    if (opening) steps.querySelector(".steps-body")?.classList.add("reveal");
    // Closed from far down a long block, the view would be left below it: bring the block back.
    else if (steps.getBoundingClientRect().top < log.getBoundingClientRect().top) {
      steps.scrollIntoView({ block: "start" });
    }
  });
  steps.appendChild(head);
  return steps;
}

// The block is running while the turn is in progress and no words are being written; once its
// answer streams, the block settles as if done.
function fillSteps(steps, turn, work) {
  const running = live.turn === turn && workingSince !== null && live.bubble === null;
  const open = openSteps.has(turn);
  const calls = callsAmong(work);
  const head = steps.querySelector(".steps-head");
  head.textContent = stepsHeading(turn, work, calls, running);
  head.setAttribute("aria-expanded", String(open));
  steps.dataset.running = running ? "yes" : "";
  for (const old of steps.querySelectorAll(".steps-tail, .steps-body")) old.remove();
  if (open) {
    steps.appendChild(stepsBody(turn, work, calls));
  } else if (running) {
    const said = work.findLast((line) => !isCallLine(line));
    if (said !== undefined) steps.appendChild(stepsTail(textOf(said)));
  }
}

// What the turn is doing while it is in progress: thinking, calling a tool, or between the two.
// After it, how long it took when the page watched it, and how many tools it called: "Thought for
// 9s", "Worked for 43s with 3 tools", or "Used 3 tools" for a turn drawn from the state.
function stepsHeading(turn, work, calls, running) {
  const tools = `${calls.length} tool${calls.length === 1 ? "" : "s"}`;
  if (running) {
    const last = work[work.length - 1];
    if (last.classList.contains("thinking")) return "Thinking…";
    return isRequest(last) ? "Calling a tool…" : "Working…";
  }
  if (turnSeconds.has(turn)) {
    const took = clockText(turnSeconds.get(turn));
    if (calls.length > 0) return `Worked for ${took} with ${tools}`;
    const thought = work.some((line) => line.classList.contains("thinking"));
    return `${thought ? "Thought" : "Worked"} for ${took}`;
  }
  return calls.length > 0 ? `Used ${tools}` : "Steps";
}

// A request, an outcome, or the person's answer to a call's card.
function isCallLine(line) {
  return line.classList.contains("tool") || line.classList.contains("system");
}

function textOf(line) {
  return line.classList.contains("assistant") ? line.dataset.source : line.textContent;
}

// The last lines of a stretch of thinking, formatted as the model wrote it, Markdown and all. Only
// the end of a long stretch is drawn, from a line break, since the tail shows its last few lines
// and it is drawn again at every frame while the thinking streams. The style sheet keeps the
// paragraphs together, so each of the few lines the tail shows carries words.
const TAIL_CHARS = 1500;

function stepsTail(text) {
  const tail = document.createElement("div");
  tail.className = "steps-tail";
  const words = document.createElement("div");
  words.className = "answer";
  const from = text.length > TAIL_CHARS ? text.indexOf("\n", text.length - TAIL_CHARS) + 1 : 0;
  renderAnswer(text.slice(from), words);
  tail.appendChild(words);
  return tail;
}

// Everything the turn did, in order: each stretch of thinking or commentary, and each run of calls
// as a row of chips.
function stepsBody(turn, work, calls) {
  const body = document.createElement("div");
  body.className = "steps-body";
  let run = [];
  const endRun = () => {
    if (run.length === 0) return;
    const row = document.createElement("div");
    row.className = "chips";
    const mine = calls.filter((call) => run.includes(call.request));
    const open = mine.find((call) => call.request === openChips.get(turn)) ?? null;
    drawChips(row, mine, open, (call) => {
      if (call === null) openChips.delete(turn);
      else openChips.set(turn, call.request);
    });
    body.appendChild(row);
    run = [];
  };
  for (const line of work) {
    if (isCallLine(line)) {
      run.push(line);
      continue;
    }
    endRun();
    // Thinking and commentary are the model's words, and formatted as its answers are.
    const text = document.createElement("div");
    const kind = line.classList.contains("thinking") ? "steps-thought" : "steps-said";
    text.className = kind + " answer";
    renderAnswer(textOf(line), text);
    body.appendChild(text);
  }
  endRun();
  return body;
}

// The button shows an icon, drawn by the style sheet; its words are its name for a screen reader
// and its tooltip.
function addCopyButton(line) {
  const copy = document.createElement("button");
  copy.type = "button";
  copy.className = "copy";
  nameCopyButton(copy, "Copy");
  copy.addEventListener("click", () => copyAnswer(line, copy));
  footOf(line).appendChild(copy);
}

// The strip along the bottom of an answer: its copy button, on the right.
function footOf(line) {
  let foot = line.querySelector(".foot");
  if (foot === null) {
    foot = document.createElement("div");
    foot.className = "foot";
    line.appendChild(foot);
  }
  return foot;
}

// Names the copy button and draws its icon: a copy icon, a check after a copy, a cross after a
// refused one. The words are its name for a screen reader and its tooltip; the icon is Lucide's,
// built from DOM calls. Without the library the button shows a glyph.
function nameCopyButton(button, words, state = "") {
  button.textContent = words;
  button.title = words;
  button.dataset.state = state;
  const lucide = window.lucide;
  const icon = state === "copied" ? "Check" : state === "refused" ? "X" : "Copy";
  if (lucide && typeof lucide.createElement === "function" && lucide[icon]) {
    button.appendChild(lucide.createElement(lucide[icon]));
  } else {
    const glyph = document.createElement("i");
    glyph.dataset.lucide = icon.toLowerCase();
    glyph.dataset.glyph = state === "copied" ? "✓" : state === "refused" ? "✗" : "⧉";
    button.appendChild(glyph);
  }
}

// Copies the answer as the agent wrote it, Markdown and all, and says so on the button for a
// moment: a check mark when it was copied, a cross when the browser refused.
async function copyAnswer(line, button) {
  let said = "Copied";
  let state = "copied";
  try {
    await navigator.clipboard.writeText(line.dataset.source);
  } catch (refused) {
    said = "Not copied";
    state = "refused";
  }
  nameCopyButton(button, said, state);
  setTimeout(() => nameCopyButton(button, "Copy"), 1500);
}

// Keeps the newest content in view while the person is at the bottom. Scrolled up, the view stays
// where it is and the "jump to latest" button shows.
function keepView() {
  if (following) log.scrollTop = log.scrollHeight;
  lastScrollTop = log.scrollTop;
  jumpButton.hidden = following;
}

function atBottom() {
  return log.scrollHeight - log.scrollTop - log.clientHeight <= 8;
}

// Draws the approval cards the server says are waiting: adds the new ones, removes the ones no
// longer waiting, and leaves a card already on screen alone. A card's id is the call's
// idempotency key, which is also what an answer is addressed with.
function drawCards(cards) {
  const waiting = new Set(cards.map((card) => card.id));
  for (const shown of approvalsSection.querySelectorAll("[data-call]")) {
    if (!waiting.has(shown.dataset.call)) shown.remove();
  }
  for (const card of cards) {
    renderApproval(card);
  }
  waitingFor(cards);
  tickDeadlines();
  keepView();
}

// How long each card has left, counted down once a second from the deadline the state gave it.
// The card itself goes only when the state says it is no longer waiting.
function tickDeadlines() {
  const clocks = approvalsSection.querySelectorAll("[data-deadline]");
  for (const clock of clocks) {
    clock.textContent = timeLeft(Number(clock.dataset.deadline) - Date.now());
  }
  if (clocks.length > 0 && ticking === null) {
    ticking = setInterval(tickDeadlines, 1000);
  } else if (clocks.length === 0 && ticking !== null) {
    clearInterval(ticking);
    ticking = null;
  }
}

// A day or more is said in days and hours, less in hours, minutes and seconds.
function timeLeft(ms) {
  if (ms <= 0) return "expired";
  const seconds = Math.ceil(ms / 1000);
  const days = Math.floor(seconds / 86400);
  const hours = Math.floor((seconds % 86400) / 3600);
  if (days > 0) return `${days}d ${hours}h left`;
  const minutes = Math.floor((seconds % 3600) / 60);
  const twoDigits = (n) => String(n).padStart(2, "0");
  const clock = hours > 0 ? `${hours}:${twoDigits(minutes)}` : String(minutes);
  return `${clock}:${twoDigits(seconds % 60)} left`;
}

// The state of the conversation, with a time limit: a server that does not answer must not hold
// the chain, and every draw behind it, forever. A read that comes back after the page moved to
// another conversation is thrown away.
async function readState() {
  const mine = generation;
  const response = await fetch(`/api/agents/${agentId}`, { signal: AbortSignal.timeout(10000) });
  if (!response.ok) throw new Error("state read answered " + response.status);
  const state = await response.json();
  if (mine !== generation) throw new Error("the page moved to another conversation");
  return state;
}

async function refreshCards() {
  drawCards((await readState()).approvals);
}

// Whether a turn's lines in the story end it: an answer, or the system line of a turn that failed
// or was refused. A turn in progress never ends in one (what it says before a call is followed by
// the call's lines).
function isFinished(story) {
  const last = story[story.length - 1];
  return last !== undefined && (last.role === "assistant" || last.role === "system");
}

// The story's lines, by turn, in turn order.
function byTurn(transcript) {
  const turns = new Map();
  for (const line of transcript) {
    if (!turns.has(line.turn)) turns.set(line.turn, []);
    turns.get(line.turn).push(line);
  }
  return turns;
}

function linesOf(turn) {
  return [...log.children].filter((line) => line.dataset.turn === String(turn));
}

// Where a turn not on screen goes: before the first line of a later turn or the first line typed
// that is not in the story yet; at the end when there is neither.
function placeFor(turn) {
  return (
    [...log.children].find(
      (line) =>
        pendingTyped.includes(line) ||
        (line.dataset.turn !== undefined && Number(line.dataset.turn) > turn),
    ) ?? null
  );
}

// The typed lines a turn's user line shows. Lines typed while the agent was busy are given to it
// as one input, their texts joined with a blank line, so each is looked for as a part of the
// story's line, in the order they were typed. Their attachments come after all the joined texts, as
// one summary each (the server renders a merged input that way), so a typed line is matched by its
// text alone, which may end at a blank line or where the summaries begin. They are taken out of the
// pending list, as are any typed before them that the turn does not show; those stay on screen as
// typed.
function takeTyped(userText) {
  const taken = [];
  let takenFiles = "";
  let from = 0;
  let lastTaken = -1;
  pendingTyped.forEach((typed, index) => {
    const text = typed.dataset.said ?? typed.textContent;
    // A text may end where the summaries begin: the summaries of the lines taken so far, then its
    // own, must start exactly there. A line with no files after none taken never ends that way.
    const files = typed.dataset.files ?? "";
    const suffix = takenFiles + files;
    for (let at = userText.indexOf(text, from); at !== -1; at = userText.indexOf(text, at + 1)) {
      const starts = at === 0 || userText.startsWith("\n\n", at - 2);
      const end = at + text.length;
      const ends =
        end === userText.length ||
        userText.startsWith("\n\n", end) ||
        (suffix !== "" && userText.startsWith(suffix, end));
      if (starts && ends) {
        taken.push(typed);
        takenFiles += files;
        lastTaken = index;
        from = end;
        return;
      }
    }
  });
  pendingTyped = pendingTyped.slice(lastTaken + 1).filter((typed) => !taken.includes(typed));
  return taken;
}

// Draws one turn from the story, in place of whatever the page shows of it: its own lines, and
// the typed lines its user line now shows when that line is not on screen yet. The page's notes
// on a decision stay, each directly after the story's request line for its call.
function drawTurn(turn, story) {
  if (story.length === 0) return;
  const shown = linesOf(turn);
  const notes = shown.filter((line) => line.dataset.tool !== undefined);
  const own = shown.filter((line) => !notes.includes(line));
  const user = story.find((line) => line.role === "user");
  const takes = user && !own.some((line) => line.classList.contains("user"));
  const replaced = [...own, ...(takes ? takeTyped(user.text) : [])];
  let before;
  if (replaced.length > 0) {
    before = [...log.children].find((line) => replaced.includes(line) || notes.includes(line));
  } else if (shown.length > 0) {
    before = shown[shown.length - 1].nextSibling;
  } else {
    before = placeFor(turn);
  }
  const lines = story.map((line) => {
    const drawn = makeLine(line.role, line.text, turn);
    if (line.call) drawn.dataset.call = line.call;
    return drawn;
  });
  placeNotes(lines, notes);
  // A marker holds the place, because the line it is taken from may itself move.
  const marker = makeLine("marker", "", null);
  log.insertBefore(marker, before);
  for (const line of [...replaced, ...notes]) line.remove();
  for (const line of lines) log.insertBefore(line, marker);
  marker.remove();
  drawSteps(turn);
}

// Puts each note on a decision after the request line of its call, the one with the note's call id
// and tool name, in the order the notes were written; a second note for the same two goes after
// the next such line. A note with no request line to follow goes last.
function placeNotes(lines, notes) {
  const next = new Map();
  for (const note of notes) {
    const { call, tool } = note.dataset;
    const key = JSON.stringify([call, tool]);
    const from = next.get(key) ?? 0;
    const at = lines.findIndex(
      (line, i) =>
        i >= from && isRequest(line) && line.dataset.call === call && requestName(line) === tool,
    );
    let index = at === -1 ? lines.length : at + 1;
    while (index < lines.length && lines[index].dataset.tool !== undefined) index++;
    lines.splice(index, 0, note);
    next.set(key, index + 1);
  }
}

// A turn drawn whole from the state, which is then done with if the state says how it ended.
function redrawTurn(turn, state) {
  const story = storyOf(state, turn);
  drawTurn(turn, story);
  if (isFinished(story)) drawnTurns.add(turn);
}

function storyOf(state, turn) {
  return state.transcript.filter((line) => line.turn === turn);
}

// What a turn that has just started was given, from the state. The lines typed here that it took
// up are tagged with it; a turn that took none was spoken to somewhere else, in another tab, and
// its message is drawn from the state.
async function drawInput(turn) {
  const user = storyOf(await readState(), turn).find((line) => line.role === "user");
  if (user === undefined) return;
  const taken = takeTyped(user.text);
  for (const typed of taken) typed.dataset.turn = String(turn);
  if (taken.length === 0 && !linesOf(turn).some((line) => line.classList.contains("user"))) {
    log.insertBefore(makeLine("user", user.text, turn), placeFor(turn));
    keepView();
  }
}

// A stream opened without a replay: events may have been missed, so the live turn's half-drawn
// words go, every turn the page has not seen end is drawn from the state, and the turn in
// progress, if any, is followed as joined in the middle. On the first open this draws the whole
// conversation.
function catchUp(state) {
  for (const line of [live.bubble, live.thinking]) if (line) line.remove();
  follow(null);
  const turns = byTurn(state.transcript);
  const last = [...turns.keys()].pop();
  for (const [turn, story] of turns) {
    if (drawnTurns.has(turn)) continue;
    drawTurn(turn, story);
    // The last turn may have started after the server saw whether the agent was working, so its own
    // lines say whether it is over.
    if (turn === last && !isFinished(story)) follow(turn);
    else drawnTurns.add(turn);
  }
}

// Every open reads the state: the cards and the working line are set from it, and an open with no
// replay catches up from it.
async function reconcile(replays) {
  const state = await readState();
  if (!replays) catchUp(state);
  drawCards(state.approvals);
  setWorking(state.working);
  // The greeting waits for the first read, so a conversation with history does not flash it; the
  // stylesheet hides it whenever the conversation has lines.
  greeting.hidden = false;
}

// Words of the answer being written: added to the open bubble's source, which is drawn again.
function say(text) {
  live.thinking = null;
  if (!live.bubble) {
    live.bubble = appendLine("assistant", "", live.turn, true);
    // Words are being written now: the work before them took this long, and the steps block
    // settles. Words that turn out to be commentary are followed by more work, and the next words
    // set the time again.
    if (live.watched && live.turn !== null) {
      turnSeconds.set(live.turn, Math.round((Date.now() - live.startedAt) / 1000));
    }
    stepsSoon(live.turn);
  }
  live.bubble.dataset.source += text;
  drawSoon(live.bubble);
  drawTyping();
}

// The end of a turn. The state says how it ended, which no event does. A turn the page watched
// from its start is finished live: a streamed answer is already on screen and is drawn again from
// the state's words, an answer that was not streamed is drawn from the state, and a turn that
// failed or was refused ends in a line of its own. Any other turn is drawn whole from the state.
// Either way its steps block is drawn as finished, with how long the turn took when the page
// watched all of it. One turn's end may be heard after the next one's start, and the next turn's
// live lines are then left alone.
async function ended(turn) {
  if (drawnTurns.has(turn)) {
    // Its lines are on screen already. The cards and the working line may still be older than the
    // end of it.
    const state = await readState();
    drawCards(state.approvals);
    setWorking(state.working);
    return;
  }
  if (live.turn !== null && live.turn !== turn) {
    const state = await readState();
    redrawTurn(turn, state);
    drawCards(state.approvals);
    return;
  }
  claim(turn);
  const { watched, startedAt, streamed, bubble } = live;
  // A streamed answer set the time when its words began; any other ending is timed now.
  if (watched && !streamed) {
    turnSeconds.set(turn, Math.round((Date.now() - startedAt) / 1000));
  }
  follow(null);
  setWorking(false);
  focusBox();
  const state = await readState();
  const story = storyOf(state, turn);
  const last = story[story.length - 1];
  if (!watched) {
    redrawTurn(turn, state);
  } else if (isFinished(story)) {
    if (last.role === "assistant" && streamed && bubble !== null) {
      bubble.dataset.source = last.text;
      drawAnswerText(bubble);
    } else {
      appendLine(last.role, last.text, turn);
    }
    drawnTurns.add(turn);
  }
  drawCards(state.approvals);
  setWorking(state.working);
  drawSteps(turn);
}

// A turn's words, thinking and calls are drawn as they are heard, unless the turn is already on
// screen as it ended.
function hearing(turn) {
  if (drawnTurns.has(turn)) return false;
  claim(turn);
  return true;
}

const handlers = {
  "turn-started": async ({ turnId: turn }) => {
    if (drawnTurns.has(turn)) return;
    if (live.turn === turn) {
      setWorking(true);
      return;
    }
    // A turn the state already showed was joined, not watched from its start.
    const known = linesOf(turn).length > 0;
    follow(turn, !known);
    setWorking(true);
    if (!known) await drawInput(turn);
  },
  // A model call begins, one made again included, and what it writes is a new draft: words and
  // thinking left over from an attempt that did not finish are removed, so neither line holds both
  // attempts'.
  "model-called": ({ turnId: turn }) => {
    if (!hearing(turn)) return;
    if (live.bubble) live.bubble.remove();
    if (live.thinking) live.thinking.remove();
    live.bubble = null;
    live.thinking = null;
    live.streamed = false;
    drawTyping();
    drawSteps(turn);
  },
  "text-delta": ({ turnId: turn, text }) => {
    if (!hearing(turn)) return;
    live.streamed = true;
    say(text);
  },
  "thinking-delta": ({ turnId: turn, text }) => {
    if (!hearing(turn)) return;
    if (!live.thinking) live.thinking = appendLine("thinking", "", turn);
    live.thinking.textContent += text;
    stepsSoon(turn);
  },
  "tool-call-requested": ({ turnId: turn, callId, toolName }) => {
    if (!hearing(turn)) return;
    if (live.bubble) finishAnswer(live.bubble);
    live.bubble = null;
    live.thinking = null;
    live.streamed = false;
    appendLine("tool", "🔧 " + toolName, turn).dataset.call = callId;
    drawSteps(turn);
    drawTyping();
  },
  // What is waiting for a person has changed, so the cards are read again.
  "approval-requested": () => refreshCards(),
  // A call that failed, was denied or ran out of time gave no result; the event does not say which.
  "tool-call-completed": ({ turnId: turn, callId, toolName, failed }) => {
    if (hearing(turn)) {
      appendLine("tool", toolName + (failed ? " failed" : " done"), turn).dataset.call = callId;
      drawSteps(turn);
    }
    return refreshCards();
  },
  "turn-ended": ({ turnId: turn }) => ended(turn),
};

// Opens the stream for the current conversation, and reads the state each time it opens.
function listen() {
  if (events) events.close();
  const source = new EventSource(`/api/agents/${agentId}/events`);
  events = source;
  // Whether this connection has received an event, and so whether the browser will hand its id
  // back, and the server replay what came after it, when the connection is restored.
  let heard = false;
  // A read that fails leaves the screen unreconciled, so this stream is closed and a new one,
  // which replays nothing, is opened after 3 seconds, and catches up when it opens. The error still
  // reaches the chain, which logs it.
  source.onopen = () => {
    const replays = heard;
    queue(() =>
      reconcile(replays).catch((error) => {
        if (events === source) reopenLater(source);
        throw error;
      }),
    );
  };
  for (const name of EVENT_NAMES) {
    source.addEventListener(name, (e) => {
      heard = true;
      const handler = handlers[name];
      if (handler) queue(() => handler(JSON.parse(e.data)));
    });
  }
  source.onerror = () => {
    // While the stream is connecting the browser reconnects on its own, and onopen reads the
    // state when it does. A response that is not an event stream (a proxy's 502 or 503, a 500
    // while the database is down) closes the stream for good, and nothing would reopen it: so the
    // page opens a new one after 3 seconds, if this is still the stream it is listening to.
    if (source.readyState === EventSource.CLOSED) reopenLater(source);
  };
}

// Closes this stream and opens a new one after 3 seconds, unless the page has moved on to another
// stream by then: asked twice for one stream, the second asking finds it replaced already.
function reopenLater(source) {
  source.close();
  setTimeout(() => {
    if (events === source) listen();
  }, 3000);
}

// Files chosen for the next message: {name, mediaType, data}, the data base64. A file is read in
// the page with FileReader.readAsDataURL, which gives "data:<type>;base64,<data>", and that is
// split at the comma. The page refuses one over 10 MB before it is read and says so; the server
// refuses what its media type or name cannot carry, with a 400.
//
// The list is the one of the conversation on screen. Each conversation has its own, which stays
// with it, in this page's memory, when Back or a changed address opens another; New chat takes the
// list along, as it does what is typed.
const MAX_ATTACHMENT_BYTES = 10 * 1024 * 1024;
let attachments = [];
// The lists of the conversations that are not on screen.
const filesElsewhere = new Map();

// The list of one conversation, the one on screen or another.
function filesOf(id) {
  if (id === agentId) return attachments;
  if (!filesElsewhere.has(id)) filesElsewhere.set(id, []);
  return filesElsewhere.get(id);
}

function readAsDataUrl(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  });
}

function showAttachments() {
  attachedList.replaceChildren(
    ...attachments.map((file) => {
      const item = document.createElement("li");
      item.textContent = file.name;
      const remove = document.createElement("button");
      remove.type = "button";
      remove.textContent = "×";
      remove.setAttribute("aria-label", `Remove ${file.name}`);
      remove.addEventListener("click", () => {
        attachments.splice(attachments.indexOf(file), 1);
        showAttachments();
        focusBox();
      });
      item.append(remove);
      return item;
    }),
  );
  attachedList.hidden = attachments.length === 0;
}

function sayAboutAttachments(message) {
  attachNote.textContent = message;
  attachNote.hidden = message === "";
}

async function attach(files) {
  // The list they were chosen for, which a file read later still goes to.
  const chosenFor = attachments;
  const refused = [];
  for (const file of files) {
    if (file.size > MAX_ATTACHMENT_BYTES) {
      refused.push(file.name);
      continue;
    }
    try {
      const url = await readAsDataUrl(file);
      const comma = url.indexOf(",");
      const header = url.slice(5, comma).split(";")[0];
      chosenFor.push({
        name: file.name,
        mediaType: file.type || header || "application/octet-stream",
        data: url.slice(comma + 1),
      });
    } catch (unreadable) {
      refused.push(file.name);
    }
  }
  sayAboutAttachments(
    refused.length === 0
      ? ""
      : `Not attached (over 10 MB, or unreadable): ${refused.join(", ")}`,
  );
  showAttachments();
}

attachButton.addEventListener("click", () => fileInput.click());
fileInput.addEventListener("change", async () => {
  await attach(Array.from(fileInput.files));
  fileInput.value = "";
  focusBox();
});

// The reason a 400 gives, from {"error": "..."}; some other 400 has no such body.
async function refusal(response) {
  try {
    return (await response.json()).error ?? "it could not be sent";
  } catch (notJson) {
    return "it could not be sent";
  }
}

async function send(event) {
  event.preventDefault();
  const text = textInput.value.trim();
  if (!text) return;
  const sent = attachments.splice(0);
  showAttachments();
  sayAboutAttachments("");
  textInput.value = "";
  recall = null;
  saveDraft();
  fitBox();
  focusBox(form);
  const mine = generation;
  const to = agentId;
  // Drawn as typed, and pending until a turn takes it up. After a reload the story shows what the
  // agent was given, and messages sent while it was busy are one line there, joined. Sending
  // brings the view back to the newest line.
  following = true;
  // As the server renders it: a blank name is no name.
  const files = sent
    .map((file) => (file.name?.trim() ? `[${file.mediaType} "${file.name}"]` : `[${file.mediaType}]`))
    .join("");
  const typed = appendLine("user", text + files, null);
  typed.dataset.said = text;
  typed.dataset.files = files;
  pendingTyped.push(typed);
  // 202 and an empty body: the line is now the agent's problem. What the agent does with it
  // arrives on the stream this page is already listening to, and the answer's words with it only
  // from a provider that streams; the state holds them either way. Sent while a turn is in
  // progress, it is accepted all the same and answered with whatever else arrived meanwhile.
  let response = null;
  try {
    response = await fetch(`/api/agents/${agentId}/messages`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ text, attachments: sent }),
    });
  } catch (networkError) {
    response = null;
  }
  if (response !== null && response.ok) return;
  const why =
    response !== null && response.status === 400
      ? "that message was refused: " + (await refusal(response))
      : "that message did not go through";
  // Not accepted, so no turn will take it up. Its files go back on its conversation's list, ahead
  // of any chosen meanwhile, so the next send carries them, or a refused one can be removed first.
  filesOf(to).unshift(...sent);
  showAttachments();
  if (mine !== generation) {
    // Its line went with the screen it was drawn on, so the text goes back to be sent again.
    giveBack(to, text);
    return;
  }
  pendingTyped = pendingTyped.filter((line) => line !== typed);
  appendLine("system", why, null);
}

// A card: what will be done, the tool, the arguments, and the two answers.
function renderApproval(card) {
  if (!card.id || approvalsSection.querySelector(`[data-call="${card.id}"]`)) return;
  const div = document.createElement("div");
  div.className = "approval-card";
  div.dataset.call = card.id;
  div.setAttribute("role", "group");
  div.setAttribute("aria-label", card.what || card.tool);
  const title = document.createElement("div");
  title.className = "approval-what";
  title.textContent = card.what || card.tool;
  const meta = document.createElement("div");
  meta.className = "approval-meta";
  const tool = document.createElement("span");
  tool.className = "approval-tool";
  tool.textContent = card.tool;
  meta.appendChild(tool);
  const deadline = Date.parse(card.deadline);
  if (!Number.isNaN(deadline)) {
    const clock = document.createElement("span");
    clock.setAttribute("role", "timer");
    clock.dataset.deadline = String(deadline);
    meta.appendChild(clock);
  }
  const args = document.createElement("pre");
  args.textContent = card.args ?? "";
  const actions = document.createElement("div");
  actions.className = "approval-actions";
  const allow = document.createElement("button");
  allow.type = "button";
  allow.className = "primary";
  allow.textContent = "Approve";
  allow.addEventListener("click", () => decide(card, "approve", div));
  const deny = document.createElement("button");
  deny.type = "button";
  deny.textContent = "Deny";
  deny.addEventListener("click", () => decide(card, "deny", div));
  actions.append(allow, deny);
  div.append(title, meta, args, actions);
  approvalsSection.appendChild(div);
}

async function decide(card, decision, div) {
  const mine = generation;
  div.querySelectorAll("button").forEach((b) => (b.disabled = true));
  let response = null;
  try {
    response = await fetch(`/api/agents/${agentId}/approvals/${card.id}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ decision, note: decision === "deny" ? "denied from the page" : "" }),
      signal: AbortSignal.timeout(10000),
    });
  } catch (networkError) {
    response = null;
  }
  if (mine !== generation) return;
  if (response === null || (response.status !== 202 && response.status !== 409)) {
    // The answer did not go through and the card is still waiting, so the buttons come back. A
    // 400 is a refusal and trying again will not help; anything else may.
    div.querySelectorAll("button").forEach((b) => (b.disabled = false));
    appendLine(
      "system",
      response !== null && response.status === 400
        ? "your answer was refused"
        : "your answer did not go through; try again",
      null,
    );
    return;
  }
  if (response.status === 202) {
    // A note on the turn the card was asked in, which stays after the request line of its call
    // when the turn is drawn again from the state.
    const said = decision === "approve" ? "you approved it" : "you denied it";
    const note = appendLine("system", said, card.turn);
    note.dataset.tool = card.tool;
    note.dataset.call = card.call;
  }
  // 202 or 409 (another tab answered first, or the deadline passed), the cards are redrawn from what
  // is waiting now rather than from the click.
  queue(refreshCards);
  focusBox(div);
}

// Clears what is on screen: a new conversation starts from nothing.
function clearScreen() {
  log.replaceChildren();
  approvalsSection.replaceChildren();
  follow(null);
  pendingTyped = [];
  turnSeconds = new Map();
  openSteps = new Set();
  openChips = new Map();
  stepsToDraw = new Set();
  drawnTurns = new Set();
  setWorking(false);
  tickDeadlines();
  following = true;
  keepView();
}

// Leaves the conversation on screen for another one. The old stream is closed first and its queued
// work is dropped, so nothing of the old conversation draws into the new one.
function openConversation(id) {
  if (events) events.close();
  generation += 1;
  useAgent(id);
  recall = null;
  clearScreen();
  listen();
}

// "New chat" takes a new id. The old conversation stays as it is, at its own address. What is typed
// in the box stays there, for the new conversation.
function startNewChat() {
  forgetDraft();
  openConversation(crypto.randomUUID());
  saveDraft();
}

// Back, Forward or an edited address: the page opens the conversation the address names, with what
// was typed and attached for it. A change the page made itself names the conversation already open. An address
// that names none is put right, without a new history entry.
window.addEventListener("hashchange", () => {
  const id = location.hash.slice(1);
  if (id === agentId) return;
  if (!UUID.test(id)) {
    history.replaceState(null, "", "#" + agentId);
    return;
  }
  filesElsewhere.set(agentId, attachments);
  openConversation(id);
  restoreDraft();
  attachments = filesElsewhere.get(id) ?? [];
  filesElsewhere.delete(id);
  sayAboutAttachments("");
  showAttachments();
});

// The message box. Enter sends and Shift+Enter starts a new line. The box grows with what is typed,
// up to the six lines the stylesheet allows, and then scrolls.

// Puts the cursor in the message box. `from` is the control the person just used, if any: the box
// takes the focus from it or from nothing, but never from another control the person has moved to,
// and never while they are selecting text in the conversation.
function focusBox(from = null) {
  const active = document.activeElement;
  const free =
    !active ||
    active === document.body ||
    active === textInput ||
    (from !== null && from.contains(active));
  if (!free) return;
  const selection = document.getSelection();
  if (selection && !selection.isCollapsed && log.contains(selection.anchorNode)) return;
  textInput.focus();
}

// Makes the box as tall as its text; the stylesheet's max-height caps it.
function fitBox() {
  textInput.style.height = "auto";
  const border = textInput.offsetHeight - textInput.clientHeight;
  textInput.style.height = textInput.scrollHeight + border + "px";
}

// What is typed and not sent yet is kept for this tab, per conversation, so a reload does not lose
// it. Storage may be missing or refuse (a private window, blocked site data); the page works
// without it, and the draft is then not kept.
function draftKey(id = agentId) {
  return "draft:" + id;
}

function saveDraft() {
  try {
    if (textInput.value) sessionStorage.setItem(draftKey(), textInput.value);
    else sessionStorage.removeItem(draftKey());
  } catch (unavailable) {
    // Not kept.
  }
}

function forgetDraft() {
  try {
    sessionStorage.removeItem(draftKey());
  } catch (unavailable) {
    // Nothing was kept.
  }
}

function restoreDraft() {
  try {
    textInput.value = sessionStorage.getItem(draftKey()) ?? "";
  } catch (unavailable) {
    textInput.value = "";
  }
  fitBox();
}

// Puts a message that did not go through back in the draft of its own conversation, ahead of what
// has been typed there since.
function giveBack(id, text) {
  const ahead = (typed) => (typed ? text + "\n\n" + typed : text);
  if (id === agentId) {
    // While an older message is recalled, what was typed is kept with the recall.
    const typed = recall ? recall.draft : textInput.value;
    recall = null;
    textInput.value = ahead(typed);
    fitBox();
    saveDraft();
    return;
  }
  try {
    sessionStorage.setItem(draftKey(id), ahead(sessionStorage.getItem(draftKey(id))));
  } catch (unavailable) {
    // Not kept.
  }
}

// What the person said in this conversation, newest first, as the screen shows it. Lines sent
// while the agent was busy are one line once the story joins them.
function earlierMessages() {
  const said = [];
  for (const line of [...log.children].reverse()) {
    if (line.classList.contains("user") && line.textContent !== said[said.length - 1]) {
      said.push(line.textContent);
    }
  }
  return said;
}

function showInBox(text) {
  textInput.value = text;
  textInput.setSelectionRange(text.length, text.length);
  fitBox();
}

// One message further back; at the oldest, it stays there. False when there is nothing to recall.
function recallOlder() {
  if (recall === null) {
    const said = earlierMessages();
    if (said.length === 0) return false;
    recall = { said, at: -1, draft: textInput.value };
  }
  if (recall.at + 1 < recall.said.length) {
    recall.at += 1;
    showInBox(recall.said[recall.at]);
  }
  return true;
}

// One message forward; past the newest, the draft that was in the box comes back.
function recallNewer() {
  recall.at -= 1;
  if (recall.at >= 0) {
    showInBox(recall.said[recall.at]);
  } else {
    const draft = recall.draft;
    recall = null;
    showInBox(draft);
  }
}

function caretOnFirstLine() {
  return !textInput.value.slice(0, textInput.selectionStart).includes("\n");
}

function caretOnLastLine() {
  return !textInput.value.slice(textInput.selectionEnd).includes("\n");
}

textInput.addEventListener("keydown", (event) => {
  // While an input method composes a word, Enter and the arrows belong to it.
  if (event.isComposing || event.keyCode === 229) return;
  if (event.key === "Enter" && !event.shiftKey) {
    event.preventDefault();
    form.requestSubmit();
  } else if (event.shiftKey || event.metaKey || event.altKey || event.ctrlKey) {
    // An arrow with a modifier moves the caret or the selection; it never recalls a message.
  } else if (event.key === "ArrowUp" && caretOnFirstLine()) {
    if (recallOlder()) event.preventDefault();
  } else if (event.key === "ArrowDown" && recall !== null && caretOnLastLine()) {
    event.preventDefault();
    recallNewer();
  } else if (event.key === "Escape") {
    recall = null;
    showInBox("");
    saveDraft();
  }
});

// Typing ends a recall: what is in the box is now the person's draft.
textInput.addEventListener("input", () => {
  recall = null;
  saveDraft();
  fitBox();
});

form.addEventListener("submit", send);

// A conversation with something in it is left only once the person confirms. Either way the cursor
// goes back to the box.
newChatButton.addEventListener("click", () => {
  if (log.children.length === 0) {
    startNewChat();
    focusBox(newChatButton);
    return;
  }
  confirmNew.returnValue = "";
  confirmNew.showModal();
});

confirmNew.addEventListener("close", () => {
  if (confirmNew.returnValue === "new") startNewChat();
  focusBox(newChatButton);
});

// Where the person scrolls decides whether the view follows new content: reaching the bottom
// follows, and scrolling up stops following. A scroll event that is neither -- content that grew
// or a card that took room between the page scrolling and the browser saying so -- changes nothing.
log.addEventListener("scroll", () => {
  const top = log.scrollTop;
  if (atBottom()) following = true;
  else if (top < lastScrollTop) following = false;
  lastScrollTop = top;
  jumpButton.hidden = following;
});

// The conversation's room changes when an approval card comes or goes and when the box grows; a
// view that was following keeps the newest line in sight.
if (typeof ResizeObserver !== "undefined") {
  new ResizeObserver(() => keepView()).observe(log);
}

jumpButton.addEventListener("click", () => {
  following = true;
  keepView();
  focusBox(jumpButton);
});

// The theme: the system's until the person chooses, then their choice, kept in the browser. The
// code colours follow: their two style sheets are switched by their media attribute.
function isDark() {
  const chosen = document.documentElement.dataset.theme;
  if (chosen !== undefined) return chosen === "dark";
  return window.matchMedia !== undefined && window.matchMedia("(prefers-color-scheme: dark)").matches;
}

function applyTheme(chosen) {
  if (chosen === null) delete document.documentElement.dataset.theme;
  else document.documentElement.dataset.theme = chosen;
  const dark = isDark();
  const codeLight = document.getElementById("code-light");
  const codeDark = document.getElementById("code-dark");
  if (codeLight && codeDark) {
    codeLight.media = chosen === null ? "(prefers-color-scheme: light)" : dark ? "not all" : "all";
    codeDark.media = chosen === null ? "(prefers-color-scheme: dark)" : dark ? "all" : "not all";
  }
  const words = dark ? "Switch to light" : "Switch to dark";
  themeButton.setAttribute("aria-label", words);
  themeButton.title = words;
}

function restoreTheme() {
  let chosen = null;
  try {
    chosen = localStorage.getItem("theme");
  } catch (unavailable) {
    chosen = null;
  }
  applyTheme(chosen === "dark" || chosen === "light" ? chosen : null);
}

themeButton.addEventListener("click", () => {
  const chosen = isDark() ? "light" : "dark";
  applyTheme(chosen);
  try {
    localStorage.setItem("theme", chosen);
  } catch (unavailable) {
    // The choice holds for this page; it is not kept.
  }
});

// Lucide draws the page's icons into the elements that name them.
if (window.lucide && typeof window.lucide.createIcons === "function") window.lucide.createIcons();
restoreTheme();
useAgent(agentId);
restoreDraft();
listen();
focusBox();
