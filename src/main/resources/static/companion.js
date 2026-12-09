"use strict";

const byId = (id) => document.getElementById(id);
const view = {
  actions: byId("actions"),
  connect: byId("connect"),
  pair: byId("pair"),
  token: byId("token"),
  pairError: byId("pair-error"),
  signOut: byId("sign-out"),
  workspace: byId("workspace"),
  chats: byId("recents-toggle"),
  sessionList: byId("session-list"),
  noRecents: byId("no-recents"),
  newChat: byId("new-chat"),
  title: byId("chat-title"),
  transcript: byId("transcript"),
  empty: byId("empty-chat"),
  messages: byId("messages"),
  liveMessages: byId("live-messages"),
  routingStatus: byId("routing-status"),
  runStatus: byId("run-status"),
  stop: byId("stop-run"),
  workspaceStatus: byId("workspace-status"),
  composer: byId("composer"),
  message: byId("message"),
  approvals: byId("approvals-toggle"),
  approvalCount: byId("approval-count"),
  approvalDialog: byId("approvals-dialog"),
  approvalList: byId("approval-list"),
  approvalFeedback: byId("approval-feedback"),
  noApprovals: byId("no-approvals"),
};

const dateFormat = new Intl.DateTimeFormat(undefined, { month: "short", day: "numeric" });
const timeFormat = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" });
const activeStatuses = new Set(["QUEUED", "RUNNING", "WAITING_FOR_APPROVAL"]);
const labels = {
  QUEUED: "Queued",
  RUNNING: "ModelFlow is working…",
  WAITING_FOR_APPROVAL: "Waiting for approval",
  FAILED: "The message could not be completed.",
  CANCELLED: "The message was cancelled.",
};
const routes = { LOCAL: "Pinned to local", CLOUD_FAST: "Pinned to fast cloud", CLOUD_STRONG: "Pinned to strong cloud" };

let connected = false;
let generation = 0;
let sessionRequest = 0;
let workspaceRequest = 0;
let timer;
let events;
let refreshing = false;
let refreshAgain = false;
let lastSessionRefresh = 0;
let selected = null;
let currentTurns = null;
let currentRun = null;
let sessions = [];
let savedApprovals = [];
let transcriptKey = "";
let approvalKey = "";
let sidebarKey = "";
let sending = false;
let changingSession = false;
let stopping = false;
const drafts = new Map();
const acting = new Set();

class RequestError extends Error {
  constructor(status) {
    super(`ModelFlow returned HTTP ${status}`);
    this.status = status;
  }
}

async function api(path, { method = "GET", data, token } = {}) {
  const headers = { "X-ModelFlow-Client": "web" };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (data !== undefined) headers["Content-Type"] = "application/json";
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 12000);
  try {
    const response = await fetch(path, {
      method,
      headers,
      body: data === undefined ? undefined : JSON.stringify(data),
      credentials: "same-origin",
      cache: "no-store",
      signal: controller.signal,
    });
    if (!response.ok) throw new RequestError(response.status);
    return response.status === 204 ? null : await response.json();
  } finally {
    window.clearTimeout(timeout);
  }
}

function showMessage(element, text = "", error = false) {
  element.hidden = !text;
  element.textContent = text;
  element.dataset.error = String(error);
}

function setWorkspaceStatus(text, error = false, source = "action") {
  showMessage(view.workspaceStatus, text, error);
  view.workspaceStatus.dataset.source = source;
}

function make(tag, className, content) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (content !== undefined) element.textContent = content;
  return element;
}

function rememberSelection(id) {
  const url = new URL(location.href);
  if (id) url.searchParams.set("chat", id);
  else url.searchParams.delete("chat");
  if (url.href !== location.href) history.replaceState(null, "", url);
}

function setConnected(value) {
  connected = value;
  generation++;
  view.connect.hidden = value;
  view.actions.hidden = !value;
  view.workspace.hidden = !value;
  view.token.value = "";
  window.clearTimeout(timer);
  timer = undefined;
  events?.close();
  events = undefined;
  if (value) {
    lastSessionRefresh = 0;
    setWorkspaceStatus("");
    renderSidebar();
    connectEvents();
    scheduleRefresh(0);
  } else {
    if (view.approvalDialog.open) view.approvalDialog.close();
    selected = null;
    currentTurns = null;
    currentRun = null;
    sessions = [];
    savedApprovals = [];
    acting.clear();
    drafts.clear();
    view.message.value = "";
    view.messages.replaceChildren();
    view.liveMessages.replaceChildren();
    view.approvalList.replaceChildren();
    view.sessionList.replaceChildren();
    view.empty.hidden = false;
    showMessage(view.runStatus);
    showMessage(view.routingStatus);
    view.stop.hidden = true;
    sidebarKey = transcriptKey = approvalKey = "";
    toggleChats(false);
  }
  updateComposer();
}

function failed(error, message, expected, element = view.workspaceStatus) {
  if (expected !== generation) return;
  if (error.status === 401) {
    setConnected(false);
    showMessage(view.pairError, "Your connection expired. Enter your access token again.", true);
    return;
  }
  if (element === view.workspaceStatus) setWorkspaceStatus(message, true);
  else showMessage(element, message, true);
}

function titleFor(id) {
  const message = sessions.find((session) => session.id === id)?.firstMessage?.trim();
  if (!message) return id ? "New chat" : "Conversation";
  const title = message.split(/\r?\n/, 1)[0];
  return title.length > 90 ? `${title.slice(0, 89)}…` : title;
}

function toggleChats(open) {
  view.workspace.dataset.chats = String(open);
  view.chats.setAttribute("aria-expanded", String(open));
}

function renderSidebar() {
  const key = JSON.stringify([sessions, selected]);
  if (key === sidebarKey) return;
  sidebarKey = key;
  view.noRecents.hidden = sessions.length > 0;
  const list = document.createDocumentFragment();
  for (const session of sessions) {
    const row = make("li");
    const button = make("button");
    button.type = "button";
    if (session.id === selected) button.setAttribute("aria-current", "true");
    const date = new Date(session.updatedAt);
    button.append(make("span", "session-name", titleFor(session.id)));
    if (Number.isFinite(date.getTime())) button.append(make("span", "session-date", dateFormat.format(date)));
    button.addEventListener("click", () => chooseChat(session.id));
    row.append(button);
    list.append(row);
  }
  view.sessionList.replaceChildren(list);
  view.title.textContent = selected ? titleFor(selected) : "New chat";
}

async function refreshSidebar(expected) {
  const request = ++sessionRequest;
  const result = await api("/api/sessions");
  if (expected !== generation || request !== sessionRequest) return;
  lastSessionRefresh = Date.now();
  sessions = result;
  renderSidebar();
  renderApprovals();
}

function selectChat(id, fromSidebar = false) {
  if (fromSidebar) toggleChats(false);
  if (selected === id) {
    if (fromSidebar) view.title.focus();
    return;
  }
  if (view.message.value) drafts.set(selected, view.message.value);
  else drafts.delete(selected);
  selected = id;
  currentTurns = null;
  currentRun = null;
  rememberSelection(id);
  transcriptKey = "";
  showMessage(view.runStatus);
  view.stop.hidden = true;
  view.messages.replaceChildren();
  view.liveMessages.replaceChildren();
  view.empty.hidden = false;
  view.message.value = drafts.get(id) || "";
  renderSidebar();
  if (fromSidebar) view.title.focus();
  updateComposer();
}

function updateComposer() {
  view.composer.querySelector("button").disabled = !selected || sending || changingSession;
}

function bubble(author, text, pending = false) {
  const side = author === "You" ? "user" : "model";
  const article = make("article", `message message-${side}${pending ? " message-pending" : ""}`);
  article.append(make("p", "message-label", author), make("p", "message-text", text));
  return article;
}

async function refreshWorkspace(expected) {
  const request = ++workspaceRequest;
  const query = currentTurns
    ? `?knownSession=${selected}&knownTurns=${currentTurns.length}` : "";
  const snapshot = await api(`/api/workspace${query}`);
  if (expected !== generation || request !== workspaceRequest) return;
  if (snapshot.id !== selected) {
    selectChat(snapshot.id);
    lastSessionRefresh = 0;
  }
  savedApprovals = snapshot.approvals;
  renderApprovals();
  showMessage(view.routingStatus, routes[snapshot.model]);
  renderTranscript(snapshot.turns, snapshot.runs);
}

function renderTranscript(turns, runs) {
  const firstRender = currentTurns === null;
  const scroll = view.transcript;
  const atEnd = scroll.scrollHeight - scroll.scrollTop - scroll.clientHeight < 72;
  if (turns) {
    currentTurns = turns;
    const items = document.createDocumentFragment();
    for (const turn of turns) items.append(bubble("You", turn.user), bubble("ModelFlow", turn.assistant));
    view.messages.replaceChildren(items);
    const summary = sessions.find((session) => session.id === selected);
    if (summary && turns.length && !summary.firstMessage) {
      summary.firstMessage = turns[0].user;
      lastSessionRefresh = 0;
      renderSidebar();
    }
  }
  const turnCount = currentTurns?.length || 0;
  const active = runs.filter((run) => activeStatuses.has(run.status)
    && (run.turnIndex < 0 || run.turnIndex >= turnCount));
  const latest = runs.at(-1);
  const problem = latest && (latest.status === "FAILED" || latest.status === "CANCELLED") ? latest : null;
  const shownRuns = problem ? [...active, problem] : active;
  const key = JSON.stringify(shownRuns);
  if (key !== transcriptKey) {
    transcriptKey = key;
    const items = document.createDocumentFragment();
    for (const run of shownRuns) {
      const item = bubble("You", run.message, true);
      if (run.status !== "RUNNING") item.append(make("p", "run-status", run.detail || labels[run.status]));
      items.append(item);
      if (run.reply) items.append(bubble("ModelFlow", run.reply));
    }
    view.liveMessages.replaceChildren(items);
  }
  view.empty.hidden = Boolean(turnCount || shownRuns.length);
  const state = active.find((run) => run.status === "WAITING_FOR_APPROVAL") || active[0];
  const status = state ? labels[state.status] : "";
  if (view.runStatus.textContent !== status) showMessage(view.runStatus, status);
  currentRun = active.find((run) => run.status !== "QUEUED")?.id || null;
  view.stop.hidden = !currentRun;
  view.stop.disabled = stopping;
  if (firstRender || atEnd) scroll.scrollTop = scroll.scrollHeight;
}

function approvalCard(item) {
  const card = make("article", "approval-card");
  const chat = make("button", "approval-chat", titleFor(item.sessionId));
  chat.type = "button";
  chat.addEventListener("click", () => {
    view.approvalDialog.close();
    chooseChat(item.sessionId);
  });
  const expires = new Date(item.expiresAt);
  const controls = make("div", "approval-buttons");
  for (const [decision, label, style] of [
    ["reject", "Reject", "quiet reject"],
    ["approve", "Approve once", "primary"],
  ]) {
    const button = make("button", style, label);
    button.type = "button";
    button.disabled = acting.has(item.id);
    button.addEventListener("click", () => answerApproval(item.id, decision));
    controls.append(button);
  }
  card.append(chat, make("pre", "approval-action", item.action));
  if (Number.isFinite(expires.getTime())) {
    card.append(make("p", "approval-expiry", `Expires at ${timeFormat.format(expires)}`));
  }
  card.append(controls);
  return card;
}

function renderApprovals() {
  const count = savedApprovals.length;
  view.approvalCount.hidden = count === 0;
  view.approvalCount.textContent = count;
  view.noApprovals.hidden = count > 0;
  const key = JSON.stringify(savedApprovals.map((row) => [row, titleFor(row.sessionId), acting.has(row.id)]));
  if (key === approvalKey) return;
  approvalKey = key;
  view.approvalList.replaceChildren(...savedApprovals.map(approvalCard));
}

async function answerApproval(id, decision) {
  if (acting.has(id)) return;
  acting.add(id);
  renderApprovals();
  showMessage(view.approvalFeedback);
  const expected = generation;
  try {
    await api(`/api/approvals/${id}/decision`, { method: "POST", data: { decision } });
    if (expected !== generation) return;
    workspaceRequest++;
    savedApprovals = savedApprovals.filter((item) => item.id !== id);
    showMessage(view.approvalFeedback, decision === "approve" ? "Approved." : "Rejected.");
  } catch (error) {
    if (expected !== generation) return;
    if (error.status === 404 || error.status === 409) {
      workspaceRequest++;
      savedApprovals = savedApprovals.filter((item) => item.id !== id);
      showMessage(view.approvalFeedback, "This request has already been handled or expired.");
    } else {
      failed(error, "Couldn’t confirm the decision. Check whether the request is still pending.", expected,
        view.approvalFeedback);
    }
  } finally {
    if (expected === generation) {
      acting.delete(id);
      renderApprovals();
      scheduleRefresh(0);
    }
  }
}

function connectEvents() {
  if (!connected || document.hidden || events || typeof EventSource !== "function") return;
  events = new EventSource("/api/workspace/events");
  events.onmessage = () => scheduleRefresh(0);
  events.onerror = () => scheduleRefresh(0);
}

function scheduleRefresh(delay = events && events.readyState === EventSource.OPEN ? 15000 : 2400) {
  window.clearTimeout(timer);
  timer = undefined;
  if (!connected || document.hidden) return;
  timer = window.setTimeout(() => {
    timer = undefined;
    refresh();
  }, delay);
}

async function refresh() {
  if (!connected || document.hidden) return;
  if (refreshing) {
    refreshAgain = true;
    return;
  }
  refreshing = true;
  const expected = generation;
  try {
    const work = [refreshWorkspace(expected)];
    if (Date.now() - lastSessionRefresh > 12000) work.push(refreshSidebar(expected));
    await Promise.all(work);
    if (expected === generation && view.workspaceStatus.dataset.source === "poll") setWorkspaceStatus("");
  } catch (error) {
    if (expected !== generation) return;
    if (error.status === 401) {
      failed(error, "", expected);
    } else if (view.workspaceStatus.hidden || view.workspaceStatus.dataset.source === "poll") {
      setWorkspaceStatus("Can’t reach ModelFlow. Reconnecting…", true, "poll");
    }
  } finally {
    refreshing = false;
    if (refreshAgain) {
      refreshAgain = false;
      scheduleRefresh(0);
    } else if (!timer) {
      scheduleRefresh();
    }
  }
}

function requestRefresh() {
  lastSessionRefresh = 0;
  scheduleRefresh(0);
}

async function changeChat(id) {
  if (changingSession) return;
  const expected = generation;
  changingSession = true;
  view.newChat.disabled = true;
  updateComposer();
  setWorkspaceStatus("");
  try {
    if (id) await api(`/api/workspace/session/${id}`, { method: "PUT" });
    else ({ id } = await api("/api/workspace/session", { method: "POST" }));
    if (expected !== generation) return;
    workspaceRequest++;
    selectChat(id, true);
  } catch (error) {
    failed(error, "Couldn’t open the chat. Try again when ModelFlow is reachable.", expected);
  } finally {
    changingSession = false;
    view.newChat.disabled = false;
    updateComposer();
    if (expected === generation) requestRefresh();
  }
}

function chooseChat(id) {
  if (id === selected) selectChat(id, true);
  else changeChat(id);
}

async function sendMessage(event) {
  event.preventDefault();
  if (sending || changingSession || !selected) return;
  const text = view.message.value.trim();
  if (!text) return;
  const expected = generation;
  const sessionId = selected;
  sending = true;
  updateComposer();
  setWorkspaceStatus("");
  try {
    await api(`/api/sessions/${sessionId}/messages`, { method: "POST", data: { message: text } });
    if (expected !== generation) return;
    if (selected === sessionId && view.message.value.trim() === text) view.message.value = "";
    if (drafts.get(sessionId)?.trim() === text) drafts.delete(sessionId);
  } catch (error) {
    failed(error, "Couldn’t confirm the send. Check the conversation before sending again.", expected);
  } finally {
    sending = false;
    updateComposer();
    if (expected === generation) requestRefresh();
  }
}

async function stopRun() {
  if (!currentRun || stopping) return;
  const expected = generation;
  stopping = view.stop.disabled = true;
  try {
    await api(`/api/runs/${currentRun}/cancel`, { method: "POST" });
  } catch (error) {
    if (error.status !== 409) failed(error, "Couldn’t stop the request.", expected);
  } finally {
    stopping = view.stop.disabled = false;
    if (expected === generation) scheduleRefresh(0);
  }
}

view.pair.addEventListener("submit", async (event) => {
  event.preventDefault();
  const token = view.token.value.trim();
  if (!token) return;
  const submit = view.pair.querySelector("button");
  submit.disabled = true;
  showMessage(view.pairError);
  try {
    await api("/api/auth/session", { method: "POST", token });
    await api("/api/auth/session");
    setConnected(true);
  } catch (error) {
    showMessage(view.pairError, error.status === 401
      ? "Check the token and use the private HTTPS address from your Mac."
      : "Can’t reach ModelFlow. Check that the Mac is running and try again.", true);
  } finally {
    view.token.value = "";
    submit.disabled = false;
  }
});

view.signOut.addEventListener("click", async () => {
  const expected = generation;
  try {
    await api("/api/auth/session", { method: "DELETE" });
    if (expected === generation) {
      rememberSelection(null);
      setConnected(false);
      showMessage(view.pairError);
    }
  } catch (error) {
    failed(error, "Couldn’t sign out. Try again when ModelFlow is reachable.", expected);
  }
});
view.chats.addEventListener("click", () => toggleChats(view.workspace.dataset.chats !== "true"));
view.newChat.addEventListener("click", () => changeChat());
view.composer.addEventListener("submit", sendMessage);
view.stop.addEventListener("click", stopRun);
view.approvals.addEventListener("click", () => {
  showMessage(view.approvalFeedback);
  view.approvalDialog.showModal();
  scheduleRefresh(0);
});
document.addEventListener("visibilitychange", () => {
  if (document.hidden) {
    events?.close();
    events = undefined;
  } else {
    connectEvents();
    requestRefresh();
  }
});
window.addEventListener("online", requestRefresh);

async function initialize() {
  try {
    await api("/api/auth/session");
    setConnected(true);
  } catch (error) {
    setConnected(false);
    if (error.status !== 401) {
      showMessage(view.pairError, "Can’t reach ModelFlow. Check that your Mac is running.", true);
    }
  }
}

initialize();
