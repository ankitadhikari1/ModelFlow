"use strict";

const byId = (id) => document.getElementById(id);
const view = {
  chatHeader: byId("chat-header"),
  connect: byId("connect"),
  pair: byId("pair"),
  pairHint: byId("pair-hint"),
  pairSubmit: byId("pair-submit"),
  pairSwitch: byId("pair-switch"),
  pin: byId("pin"),
  pinLabel: byId("pin-label"),
  token: byId("token"),
  tokenLabel: byId("token-label"),
  pairError: byId("pair-error"),
  menuToggle: byId("menu-toggle"),
  menu: byId("workspace-menu"),
  menuVerification: byId("menu-verification"),
  verificationDialog: byId("verification-dialog"),
  verificationProject: byId("verification-project"),
  verificationCommand: byId("verification-command"),
  verificationRun: byId("verification-run"),
  verificationStatus: byId("verification-status"),
  verificationHistory: byId("verification-history"),
  verificationRuns: byId("verification-runs"),
  verificationResult: byId("verification-result"),
  signOut: byId("sign-out"),
  workspace: byId("workspace"),
  chats: byId("recents-toggle"),
  backToChat: byId("back-to-chat"),
  sessionList: byId("session-list"),
  noRecents: byId("no-recents"),
  newChat: byId("new-chat"),
  topNewChat: byId("top-new-chat"),
  deleteChatIcon: byId("delete-chat-icon"),
  deleteChatDialog: byId("delete-chat-dialog"),
  deleteChatForm: byId("delete-chat-form"),
  deleteChatDescription: byId("delete-chat-description"),
  deleteChatError: byId("delete-chat-error"),
  cancelDeleteChat: byId("cancel-delete-chat"),
  confirmDeleteChat: byId("confirm-delete-chat"),
  showCommands: byId("show-commands"),
  title: byId("chat-title"),
  transcript: byId("transcript"),
  empty: byId("empty-chat"),
  promptStarters: byId("prompt-starters"),
  messages: byId("messages"),
  imageGallery: byId("image-gallery"),
  imageGalleryStatus: byId("image-gallery-status"),
  generatedImages: byId("generated-images"),
  generateImage: byId("generate-image"),
  imageMode: byId("image-mode"),
  liveMessages: byId("live-messages"),
  routingStatus: byId("routing-status"),
  routedModel: byId("routed-model"),
  runStatus: byId("run-status"),
  stop: byId("stop-run"),
  stopLabel: byId("stop-label"),
  workspaceStatus: byId("workspace-status"),
  composer: byId("composer"),
  message: byId("message"),
  send: byId("send-message"),
  startRecording: byId("start-recording"),
  stopRecording: byId("stop-recording"),
  commandPicker: byId("command-picker"),
  commandOptions: byId("command-options"),
  commandDialog: byId("command-dialog"),
  commandTitle: byId("command-title"),
  commandContent: byId("command-content"),
  localThinking: byId("local-thinking"),
  modelControl: byId("model-control"),
  modelPicker: byId("model-picker"),
  modelChoice: byId("model-choice"),
  modelOptions: byId("model-options"),
  approvals: byId("approvals-toggle"),
  menuApprovals: byId("menu-approvals"),
  approvalCount: byId("approval-count"),
  menuApprovalCount: byId("menu-approval-count"),
  approvalPopup: byId("approval-popup"),
  approvalPopupChat: byId("approval-popup-chat"),
  approvalPopupAction: byId("approval-popup-action"),
  approvalPopupButtons: byId("approval-popup-buttons"),
  approvalPopupFeedback: byId("approval-popup-feedback"),
  dismissApproval: byId("dismiss-approval"),
  approvalAnnouncement: byId("approval-announcement"),
  approvalDialog: byId("approvals-dialog"),
  approvalList: byId("approval-list"),
  approvalFeedback: byId("approval-feedback"),
  noApprovals: byId("no-approvals"),
  usage: byId("usage-toggle"),
  usageDialog: byId("usage-dialog"),
  usageChat: byId("usage-chat"),
  usageAll: byId("usage-all"),
  usageRefresh: byId("usage-refresh"),
  usageStatus: byId("usage-status"),
  usageReport: byId("usage-report"),
  usageContext: byId("usage-context"),
  usageMetrics: byId("usage-metrics"),
  usageNotes: byId("usage-notes"),
  usageBreakdown: byId("usage-breakdown"),
  usageModels: byId("usage-models"),
};

const dateFormat = new Intl.DateTimeFormat(undefined, { month: "short", day: "numeric" });
const timeFormat = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" });
const numberFormat = new Intl.NumberFormat();
const activeStatuses = new Set(["QUEUED", "RUNNING", "WAITING_FOR_APPROVAL"]);
const labels = {
  QUEUED: "Waiting in queue",
  WAITING_FOR_APPROVAL: "Waiting for approval",
  FAILED: "The message could not be completed.",
  CANCELLED: "The message was cancelled.",
};
const tiers = { LOCAL: "Local", CLOUD_FAST: "Fast cloud", CLOUD_STRONG: "Strong cloud" };
const modelChoices = Array.from(view.modelOptions.children);
const modelDescriptions = modelChoices.map((option) => option.querySelector(".model-detail").textContent);
const recordingFormats = ["audio/webm;codecs=opus", "audio/mp4", "audio/ogg;codecs=opus"];
const recordingLimit = 10 * 1024 * 1024;
const markdown = window.markdownit?.({ html: false, breaks: true, linkify: true });
const markdownSources = new WeakMap();

if (markdown) {
  markdown.renderer.rules.table_open = () => '<div class="markdown-table"><table>\n';
  markdown.renderer.rules.table_close = () => "</table></div>\n";
  // Table alignment uses classes because the companion's CSP blocks inline styles.
  for (const type of ["th_open", "td_open"]) {
    markdown.renderer.rules[type] = (tokens, index, options, _env, renderer) => {
      const token = tokens[index];
      const style = token.attrIndex("style");
      if (style !== -1) {
        const [, alignment] = token.attrs.splice(style, 1)[0];
        token.attrSet("class", `align-${alignment.slice("text-align:".length)}`);
      }
      return renderer.renderToken(tokens, index, options);
    };
  }
}

let connected = false;
let generation = 0;
let sessionRequest = 0;
let workspaceRequest = 0;
let usageRequest = 0;
let usageScope = "chat";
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
let modelNames = {};
let pinnedModel = null;
let localThinking = null;
let approvalKey = "";
let sidebarKey = "";
let sending = false;
let imageMode = false;
let changingSession = false;
let chatToDelete = null;
let pendingModel;
let stoppingRun = null;
let popupApproval = null;
let dismissedApprovals = new Set();
let commandCatalog = null;
let commandMatches = [];
let commandSelection = 0;
let commandsDismissed = false;
let voiceCapture = null;
let speakReplies = false;
const drafts = new Map();
const acting = new Set();
const liveCards = new Map();
const completedRuns = new Map();
const openDiffs = new Set();

class RequestError extends Error {
  constructor(status) {
    super(`ModelFlow returned HTTP ${status}`);
    this.status = status;
  }
}

async function api(path, { method = "GET", data, body, token, timeoutMs = 12000 } = {}) {
  const headers = { "X-ModelFlow-Client": "web" };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (data !== undefined) {
    headers["Content-Type"] = "application/json";
    body = JSON.stringify(data);
  }
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), timeoutMs);
  try {
    const response = await fetch(path, {
      method,
      headers,
      body,
      credentials: "same-origin",
      cache: "no-store",
      signal: controller.signal,
    });
    // A proxy (Tailscale Serve) answers 502-504 when ModelFlow on the computer is not running.
    connectionLost(response.status >= 502 && response.status <= 504);
    if (!response.ok) throw new RequestError(response.status);
    return response.status === 204 ? null : await response.json();
  } catch (error) {
    if (error instanceof TypeError) connectionLost(true); // network failure: computer asleep or offline
    throw error;
  } finally {
    window.clearTimeout(timeout);
  }
}

let connectionBanner;

/** Shows a banner while ModelFlow is unreachable; the next successful request hides it. */
function connectionLost(lost) {
  if (!lost) {
    if (connectionBanner) connectionBanner.hidden = true;
    return;
  }
  if (!connectionBanner) {
    connectionBanner = document.createElement("div");
    connectionBanner.className = "connection-banner";
    connectionBanner.setAttribute("role", "status");
    connectionBanner.textContent = "Can’t reach ModelFlow on your computer. Retrying…";
    document.body.prepend(connectionBanner);
  }
  connectionBanner.hidden = false;
}

// Saves an offline page in this browser, so opening ModelFlow while the computer is unreachable explains
// what to check instead of showing a blank page. Service workers need HTTPS or localhost, which both cover.
if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("/sw.js").catch(() => {
    // Private browsing or an unsupported browser: the app works the same, without the offline page.
  });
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

function renderMarkdown(element, source) {
  if (markdownSources.get(element) === source) return;
  if (markdown) {
    element.classList.add("markdown-text");
    element.innerHTML = markdown.render(source);
  } else {
    element.textContent = source;
  }
  markdownSources.set(element, source);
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
  view.chatHeader.hidden = !value;
  view.menuToggle.hidden = !value;
  view.workspace.hidden = !value;
  setPairMethod(false);
  window.clearTimeout(timer);
  timer = undefined;
  events?.close();
  events = undefined;
  if (value) {
    dismissedApprovals = readDismissedApprovals();
    lastSessionRefresh = 0;
    setWorkspaceStatus("");
    renderSidebar();
    connectEvents();
    scheduleRefresh(0);
  } else {
    toggleMenu(false);
    if (view.approvalDialog.open) view.approvalDialog.close();
    if (view.usageDialog.open) view.usageDialog.close();
    if (view.verificationDialog.open) view.verificationDialog.close();
    if (view.commandDialog.open) view.commandDialog.close();
    if (view.imageGallery.open) view.imageGallery.close();
    view.generatedImages.replaceChildren();
    imageMode = false;
    if (view.deleteChatDialog.open) view.deleteChatDialog.close();
    discardVoiceCapture();
    stopSpeaking();
    speakReplies = false;
    commandCatalog = null;
    closeCommandPicker();
    setModelOptions(false);
    selected = null;
    currentTurns = null;
    currentRun = null;
    stoppingRun = null;
    pendingModel = undefined;
    modelNames = {};
    pinnedModel = null;
    localThinking = null;
    view.localThinking.checked = false;
    sessions = [];
    savedApprovals = [];
    dismissedApprovals.clear();
    saveDismissedApprovals();
    acting.clear();
    drafts.clear();
    liveCards.clear();
    completedRuns.clear();
    openDiffs.clear();
    view.message.value = "";
    view.messages.replaceChildren();
    view.liveMessages.replaceChildren();
    view.approvalList.replaceChildren();
    view.approvalAnnouncement.textContent = "";
    view.sessionList.replaceChildren();
    view.empty.hidden = false;
    view.runStatus.textContent = "";
    view.routingStatus.hidden = true;
    sidebarKey = approvalKey = "";
    renderApprovals();
    toggleChats(false);
  }
  renderModelPicker();
  updateComposer();
}

function failed(error, message, expected, element = view.workspaceStatus) {
  if (expected !== generation) return;
  if (error.status === 401) {
    setConnected(false);
    showMessage(view.pairError, "Your connection expired. Sign in again.", true);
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
  if (open) closeCommandPicker();
  if (open) setModelOptions(false);
  view.workspace.dataset.chats = String(open);
}

function toggleMenu(open, restoreFocus = false) {
  view.menu.hidden = !open;
  view.menuToggle.setAttribute("aria-expanded", String(open));
  if (open) view.chats.focus();
  else if (restoreFocus) view.menuToggle.focus();
}

function renderSidebar() {
  const key = JSON.stringify([sessions, selected]);
  if (key === sidebarKey) return;
  sidebarKey = key;
  view.noRecents.hidden = sessions.length > 0;
  const list = document.createDocumentFragment();
  for (const session of sessions) {
    const row = make("li");
    const button = make("button", "session-open");
    const title = titleFor(session.id);
    button.type = "button";
    if (session.id === selected) button.setAttribute("aria-current", "true");
    const date = new Date(session.updatedAt);
    button.append(make("span", "session-name", title));
    if (Number.isFinite(date.getTime())) button.append(make("span", "session-date", dateFormat.format(date)));
    button.addEventListener("click", () => chooseChat(session.id));
    const deleteButton = make("button", "quiet icon-button session-delete");
    deleteButton.type = "button";
    deleteButton.title = "Delete chat";
    deleteButton.setAttribute("aria-label", `Delete chat ${title}`);
    deleteButton.setAttribute("aria-haspopup", "dialog");
    deleteButton.append(view.deleteChatIcon.content.cloneNode(true));
    deleteButton.addEventListener("click", () => confirmChatDeletion(session.id));
    row.append(button, deleteButton);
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
  if (voiceCapture) {
    discardVoiceCapture();
    setWorkspaceStatus("");
  }
  stopSpeaking();
  closeCommandPicker();
  setModelOptions(false);
  selected = id;
  currentTurns = null;
  currentRun = null;
  stoppingRun = null;
  rememberSelection(id);
  liveCards.clear();
  completedRuns.clear();
  openDiffs.clear();
  view.runStatus.textContent = "";
  view.messages.replaceChildren();
  view.liveMessages.replaceChildren();
  view.empty.hidden = false;
  renderRouting();
  view.message.value = drafts.get(id) || "";
  renderSidebar();
  if (fromSidebar) view.title.focus();
  updateComposer();
}

function updateComposer() {
  const recording = voiceCapture?.recorder?.state === "recording";
  const busy = !connected || !selected || sending || changingSession || pendingModel !== undefined || Boolean(voiceCapture);
  view.startRecording.hidden = Boolean(recording);
  view.startRecording.disabled = busy;
  view.stopRecording.hidden = !recording;
  view.send.hidden = recording;
  view.send.disabled = busy;
  view.imageMode.disabled = busy;
  view.imageMode.setAttribute("aria-pressed", String(imageMode));
  view.newChat.disabled = changingSession;
  view.topNewChat.disabled = changingSession;
  for (const button of view.promptStarters.querySelectorAll("button")) button.disabled = busy;
  renderStop();
}

function renderStop() {
  const stopping = currentRun !== null && stoppingRun === currentRun;
  view.stop.hidden = currentRun === null;
  view.stop.disabled = stopping;
  const label = stopping ? "Stopping…" : "Stop";
  if (view.stopLabel.textContent !== label) view.stopLabel.textContent = label;
  view.stop.setAttribute("aria-label", stopping ? "Stopping generation" : "Stop generation");
  const placeholder = imageMode ? "Describe the image to generate…"
    : currentRun === null ? "Message ModelFlow…" : "Queue a follow-up…";
  if (view.message.placeholder !== placeholder) view.message.placeholder = placeholder;
}

function renderModelPicker() {
  const model = pendingModel === undefined ? pinnedModel : pendingModel;
  const label = tiers[model] || "Automatic";
  if (view.modelChoice.textContent !== label) view.modelChoice.textContent = label;
  view.modelPicker.disabled = !connected || !selected;
  view.modelPicker.setAttribute("aria-disabled", String(view.modelPicker.disabled || pendingModel !== undefined));
  view.localThinking.disabled = !connected || !selected;
  modelChoices.forEach((option, index) => {
    const tier = option.dataset.model;
    option.setAttribute("aria-selected", String(tier === (model || "")));
    const detail = option.querySelector(".model-detail");
    const description = modelNames[tier] || modelDescriptions[index];
    if (detail.textContent !== description) detail.textContent = description;
  });
}

function setModelOptions(open, restoreFocus = false) {
  if (open && (view.modelPicker.disabled || pendingModel !== undefined)) return;
  view.modelOptions.hidden = !open;
  view.modelPicker.setAttribute("aria-expanded", String(open));
  if (open) {
    closeCommandPicker();
    (view.modelOptions.querySelector('[aria-selected="true"]') || modelChoices[0]).focus();
  } else if (restoreFocus) {
    view.modelPicker.focus();
  }
}

function handleModelKeys(event) {
  if (view.modelOptions.hidden) {
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      setModelOptions(true);
    }
    return;
  }
  const index = modelChoices.indexOf(document.activeElement);
  switch (event.key) {
    case "ArrowUp":
    case "ArrowDown": {
      event.preventDefault();
      const offset = event.key === "ArrowUp" ? -1 : 1;
      modelChoices[(index + offset + modelChoices.length) % modelChoices.length].focus();
      break;
    }
    case "Home":
    case "End":
      event.preventDefault();
      modelChoices[event.key === "Home" ? 0 : modelChoices.length - 1].focus();
      break;
    case " ":
    case "Enter":
      if (index === -1) break;
      event.preventDefault();
      selectModel(modelChoices[index].dataset.model || null);
      break;
    case "Escape":
      event.preventDefault();
      setModelOptions(false, true);
      break;
    case "Tab":
      setModelOptions(false, true);
      break;
  }
}

async function selectModel(model) {
  setModelOptions(false, true);
  if (!connected || !selected || pendingModel !== undefined || model === pinnedModel) return;
  const expected = generation;
  pendingModel = model;
  renderModelPicker();
  updateComposer();
  setWorkspaceStatus("");
  try {
    await api("/api/workspace/model", { method: "PUT", data: { model } });
    if (expected !== generation) return;
    workspaceRequest++;
    pinnedModel = model;
  } catch (error) {
    failed(error, "Couldn’t change the routing model.", expected);
  } finally {
    if (expected === generation) {
      pendingModel = undefined;
      renderModelPicker();
      updateComposer();
      scheduleRefresh(0);
    }
  }
}

function commandRow(command) {
  const button = make("button", "command-row");
  button.type = "button";
  const description = command.name === "/listen" ? "Speak a message using this device’s microphone"
    : command.name === "/exit" || command.name === "/quit" ? "Sign out of the browser"
      : command.description;
  button.append(make("code", "", command.name), make("span", "", description));
  button.addEventListener("click", () => chooseCommand(command, true));
  return button;
}

function closeCommandPicker() {
  commandsDismissed = true;
  commandMatches = [];
  view.commandPicker.hidden = true;
  view.message.removeAttribute("aria-activedescendant");
}

function renderCommandPicker() {
  const prefix = view.message.value.trimStart().toLowerCase();
  commandMatches = !commandsDismissed && prefix.startsWith("/")
    ? (commandCatalog || []).filter((command) => command.name.startsWith(prefix)) : [];
  view.commandPicker.hidden = commandMatches.length === 0;
  view.commandOptions.replaceChildren(...commandMatches.map((command, index) => {
    const button = commandRow(command);
    button.id = `command-option-${index}`;
    button.tabIndex = -1;
    button.setAttribute("role", "option");
    return button;
  }));
  if (commandMatches.length) highlightCommand(0);
  else view.message.removeAttribute("aria-activedescendant");
}

function highlightCommand(index) {
  commandSelection = (index + commandMatches.length) % commandMatches.length;
  Array.from(view.commandOptions.children).forEach((option, position) => {
    option.setAttribute("aria-selected", String(position === commandSelection));
  });
  const option = view.commandOptions.children[commandSelection];
  view.message.setAttribute("aria-activedescendant", option.id);
  option.scrollIntoView({ block: "nearest" });
}

function chooseCommand(command, run) {
  if (view.send.disabled) return;
  if (view.commandDialog.open) view.commandDialog.close();
  toggleChats(false);
  view.message.value = command.name + (command.takesArgument ? " " : "");
  closeCommandPicker();
  view.message.focus();
  if (run && !command.takesArgument) view.composer.requestSubmit();
}

function handleComposerKey(event) {
  if (event.isComposing || event.altKey) return;
  if (event.key === "Enter" && !event.shiftKey && (event.ctrlKey || event.metaKey)) {
    event.preventDefault();
    if (!view.send.disabled) view.composer.requestSubmit();
    return;
  }
  if (event.ctrlKey || event.metaKey) return;
  if (event.key === "Enter" && voiceCapture?.recorder?.state === "recording") {
    event.preventDefault();
    voiceCapture.recorder.stop();
    return;
  }
  if (event.shiftKey) return;
  if (commandMatches.length) {
    switch (event.key) {
      case "ArrowDown":
      case "ArrowUp":
        event.preventDefault();
        highlightCommand(commandSelection + (event.key === "ArrowDown" ? 1 : -1));
        return;
      case "Tab":
      case "Enter":
        event.preventDefault();
        chooseCommand(commandMatches[commandSelection], event.key === "Enter");
        return;
      case "Escape":
        event.preventDefault();
        closeCommandPicker();
        return;
    }
  }
  if (event.key === "Enter" && (imageMode || view.message.value.trimStart().startsWith("/"))) {
    event.preventDefault();
    if (!view.send.disabled) view.composer.requestSubmit();
  }
}

function userBubble(text, pending = false) {
  const article = make("article", `message message-user${pending ? " message-pending" : ""}`);
  article.append(make("p", "message-label", "You"), make("p", "message-text", text));
  return article;
}

function modelLabel(tier, model) {
  return [tiers[tier], model].filter(Boolean).join(" · ");
}

function answeredModel(turn) {
  if (turn.image) return turn.image.model;
  const lastStream = turn.usage?.findLast((stream) => stream.tier === turn.model && stream.completed);
  return modelLabel(turn.model, lastStream?.model);
}

function renderRouting(run) {
  const turn = currentTurns?.at(-1);
  let model = "";
  if (run?.imageModel) model = `In use · ${run.imageModel}`;
  else if (run?.model) model = `In use · ${modelLabel(run.model, modelNames[run.model])}`;
  else if (run?.status === "RUNNING") model = "Selecting a model…";
  else if (turn) model = `Last used · ${answeredModel(turn)}`;
  view.routingStatus.hidden = !model;
  view.routingStatus.dataset.active = String(Boolean(run?.model || run?.imageModel));
  if (view.routedModel.textContent !== model) view.routedModel.textContent = model;
}

function thinkingBlock(open) {
  const details = make("details", "thinking");
  details.open = open;
  const summary = make("summary", "", "Thinking");
  const text = make("div", "thinking-text");
  const truncated = make("p", "thinking-note", "Additional thinking text was omitted.");
  details.append(summary, text, truncated);
  return { details, summary, text, truncated };
}

function updateThinking(block, run) {
  block.details.hidden = !run?.thinking;
  if (!run?.thinking) return;
  const label = run.status === "RUNNING" && !run.reply ? "Thinking…" : "Thinking";
  if (block.summary.textContent !== label) block.summary.textContent = label;
  renderMarkdown(block.text, run.thinking);
  block.truncated.hidden = !run.thinkingTruncated;
}

function diffStats(added, removed) {
  const stats = make("span", "diff-stats");
  if (added != null && removed != null) {
    const plus = make("span", "diff-added", `+${numberFormat.format(added)}`);
    plus.setAttribute("aria-label", `${added} lines added`);
    const minus = make("span", "diff-removed", `−${numberFormat.format(removed)}`);
    minus.setAttribute("aria-label", `${removed} lines removed`);
    stats.append(plus, minus);
  }
  return stats;
}

function diffPatch(change) {
  const patch = make("div", "diff-patch");
  patch.tabIndex = 0;
  patch.setAttribute("aria-label", "Diff with old and new line numbers");
  for (const hunk of change.hunks) {
    const header = `@@ -${hunk.oldStart},${hunk.oldCount} +${hunk.newStart},${hunk.newCount} @@`;
    patch.append(make("div", "diff-hunk", header));
    let oldLine = hunk.oldStart;
    let newLine = hunk.newStart;
    for (const line of hunk.lines) {
      const marker = line[0];
      if (marker === "\\") {
        patch.append(make("div", "diff-note", line));
        continue;
      }
      const row = make("div", `diff-row ${marker === "+" ? "diff-insertion" : marker === "-" ? "diff-deletion" : ""}`);
      row.append(make("span", "diff-number", marker === "+" ? "" : String(oldLine++)),
        make("span", "diff-number", marker === "-" ? "" : String(newLine++)),
        make("span", "diff-marker", marker),
        make("code", "diff-line", line.slice(1)));
      patch.append(row);
    }
  }
  if (change.notice) patch.append(make("p", "diff-note", change.notice));
  return patch;
}

function diffCard(change) {
  const details = make("details", "diff-card");
  const summary = make("summary", "diff-summary");
  const file = make("span", "diff-file");
  const operation = { CREATED: "Created", MODIFIED: "Edited", DELETED: "Deleted" }[change.kind];
  const path = make("code", "diff-path");
  for (const part of change.path.split(/(?<=[/\\])/)) path.append(part, make("wbr"));
  file.append(make("span", "diff-operation", operation), path);
  const toggle = make("span", "diff-toggle");
  toggle.append(make("span", "diff-show", "Show details"), make("span", "diff-hide", "Hide details"));
  summary.append(file, diffStats(change.added, change.removed), toggle);
  details.append(summary);
  details.open = openDiffs.has(change.id);
  if (details.open) details.append(diffPatch(change));
  details.addEventListener("toggle", () => {
    if (details.open) {
      openDiffs.add(change.id);
      if (details.children.length === 1) details.append(diffPatch(change));
    } else {
      openDiffs.delete(change.id);
    }
  });
  return details;
}

function fileChangesPanel() {
  const panel = make("section", "file-changes");
  panel.setAttribute("aria-label", "File changes");
  panel.hidden = true;
  panel.append(make("div", "diff-totals"), make("div", "diff-cards"));
  return panel;
}

function renderFileChanges(panel, changes = []) {
  if (!changes.length) return;
  const [totals, cards] = panel.children;
  if (cards.children.length === changes.length) return;
  for (const change of changes.slice(cards.children.length)) cards.append(diffCard(change));
  const files = new Set(changes.map((change) => change.path)).size;
  const counted = changes.filter((change) => change.added != null && change.removed != null);
  totals.replaceChildren(make("span", "", `${files} ${files === 1 ? "file" : "files"} changed`));
  if (counted.length) {
    if (counted.length < changes.length) totals.append(make("span", "diff-known", "Known totals"));
    totals.append(diffStats(counted.reduce((sum, change) => sum + change.added, 0),
      counted.reduce((sum, change) => sum + change.removed, 0)));
  }
  totals.hidden = changes.length < 2;
  panel.hidden = false;
}

function requestTokens(usage) {
  if (!usage?.some((stream) => stream.inputTokens || stream.outputTokens || stream.totalTokens)) {
    return "Token counts unavailable";
  }
  let input = 0;
  let output = 0;
  let total = 0;
  let partial = false;
  for (const stream of usage) {
    input += stream.inputTokens;
    output += stream.outputTokens;
    total += stream.totalTokens;
    partial ||= !stream.completed || !(stream.inputTokens || stream.outputTokens || stream.totalTokens);
  }
  return `${numberFormat.format(input)} in · ${numberFormat.format(output)} out · ${numberFormat.format(total)} tokens${partial ? " (partial)" : ""}`;
}

function savedReply(turn, index) {
  const reply = make("article", "message message-model");
  const body = make("div", "message-text");
  reply.append(make("p", "message-label", `ModelFlow · ${answeredModel(turn)}`));
  const run = completedRuns.get(index);
  if (turn.image) {
    reply.append(imageCard(turn.image.filename, `Generated image for: ${turn.user}`));
    if (run?.detail) reply.append(make("p", "run-activity", run.detail));
    return reply;
  }
  renderMarkdown(body, turn.assistant);
  reply.append(body);
  if (run?.thinking) {
    const block = thinkingBlock(false);
    updateThinking(block, run);
    body.before(block.details);
  }
  if (run?.tools?.length) {
    const tools = toolPanel(run.id);
    renderToolActivities(tools, run.tools);
    body.before(tools);
  }
  if (turn.fileChanges?.length) {
    const changes = fileChangesPanel();
    renderFileChanges(changes, turn.fileChanges);
    body.before(changes);
  }
  reply.append(make("p", "request-usage", `Completed · ${requestTokens(turn.usage)}`));
  return reply;
}

function toolPanel(runId) {
  const panel = make("details", "tool-activities");
  panel.open = liveCards.get(runId)?.tools.open || false;
  panel.append(make("summary"), make("ul", "tool-list"));
  return panel;
}

function renderToolActivities(panel, tools = []) {
  panel.hidden = !tools.length;
  const [summary, list] = panel.children;
  const running = tools.filter((tool) => tool.status === "REQUESTED").length;
  const count = tools.length;
  const label = `${count} tool call${count === 1 ? "" : "s"}${running ? ` · ${running} running` : ""}`;
  if (summary.textContent !== label) summary.textContent = label;
  tools.forEach((tool, index) => {
    let item = list.children[index];
    if (!item) {
      item = make("li", "tool-activity");
      item.append(make("span", "tool-name", tool.name), make("span", "tool-status"));
      list.append(item);
    }
    if (item.dataset.status === tool.status) return;
    item.dataset.status = tool.status;
    item.lastElementChild.textContent = { REQUESTED: "Running", RETURNED: "Done", FAILED: "Failed", STOPPED: "Stopped" }[tool.status];
  });
}

function runActivity(run) {
  if (run.status !== "RUNNING") return run.detail || labels[run.status];
  const tools = run.tools?.filter((tool) => tool.status === "REQUESTED") || [];
  if (tools.length === 1) return `Running ${tools[0].name}…`;
  if (tools.length > 1) return `Running ${tools.length} tool calls…`;
  if (run.progress) return run.progress;
  if (run.reply) return "Writing…";
  if (!run.model) return "Selecting a model…";
  return "Thinking…";
}

function renderLiveRuns(runs) {
  const ids = runs.map((run) => run.id);
  const changed = ids.length !== liveCards.size || ids.some((id) => !liveCards.has(id));
  for (const run of runs) {
    let card = liveCards.get(run.id);
    if (!card) {
      const user = userBubble(run.message, true);
      const assistant = make("article", "message message-model live-reply");
      const label = make("p", "message-label");
      const thought = thinkingBlock(true);
      const tools = toolPanel(run.id);
      const fileChanges = fileChangesPanel();
      const reply = make("div", "message-text");
      const activity = make("p", "run-activity");
      assistant.append(label, thought.details, tools, fileChanges, reply, activity);
      card = { user, assistant, label, thought, tools, fileChanges, reply, activity };
      liveCards.set(run.id, card);
    }
    const model = run.imageModel || modelLabel(run.model, modelNames[run.model]);
    card.label.textContent = model ? `ModelFlow · ${model}` : "ModelFlow";
    updateThinking(card.thought, run);
    renderToolActivities(card.tools, run.tools);
    renderFileChanges(card.fileChanges, run.fileChanges);
    renderMarkdown(card.reply, run.reply || "");
    card.reply.hidden = !run.reply;
    const status = runActivity(run);
    const activity = run.thinking && status === "Thinking…" ? "" : status;
    if (card.activity.textContent !== activity) showMessage(card.activity, activity);
    card.activity.dataset.active = String(run.status === "RUNNING");
    card.activity.dataset.error = String(run.status === "FAILED");
  }
  if (changed) {
    for (const id of liveCards.keys()) {
      if (!ids.includes(id)) liveCards.delete(id);
    }
    view.liveMessages.replaceChildren(...ids.flatMap((id) => {
      const { user, assistant } = liveCards.get(id);
      return [user, assistant];
    }));
  }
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
  const pending = new Set(savedApprovals.map((item) => item.id));
  const count = dismissedApprovals.size;
  for (const id of dismissedApprovals) {
    if (!pending.has(id)) dismissedApprovals.delete(id);
  }
  if (count !== dismissedApprovals.size) saveDismissedApprovals();
  renderApprovals();
  modelNames = snapshot.models || {};
  pinnedModel = snapshot.model;
  renderModelPicker();
  if (localThinking === null) {
    localThinking = snapshot.localThinking === true;
    view.localThinking.checked = localThinking;
  }
  renderTranscript(snapshot.turns, snapshot.runs);
}

function renderTranscript(turns, runs) {
  const firstRender = currentTurns === null;
  const previous = currentTurns || [];
  const previousTurns = previous.length;
  const scroll = view.transcript;
  const atEnd = scroll.scrollHeight - scroll.scrollTop - scroll.clientHeight < 72;
  if (turns) {
    currentTurns = turns;
    if (!firstRender && speakReplies) {
      for (const turn of turns.slice(previousTurns)) {
        if (!turn.image && turn.assistant.trim()) window.speechSynthesis.speak(new SpeechSynthesisUtterance(turn.assistant));
      }
    }
  }
  const changedActivity = new Set();
  for (const run of runs) {
    if ((!run.thinking && !run.tools?.length && !(run.imageModel && run.detail)) || run.status !== "COMPLETED"
        || currentTurns?.[run.turnIndex]?.user !== run.message || completedRuns.has(run.turnIndex)) continue;
    completedRuns.set(run.turnIndex, run);
    changedActivity.add(run.turnIndex);
  }
  if (turns || changedActivity.size) {
    const items = document.createDocumentFragment();
    const nodes = view.messages.children;
    currentTurns.forEach((turn, index) => {
      if (index >= previousTurns) {
        items.append(userBubble(turn.user), savedReply(turn, index));
      } else if (previous[index] !== turn && JSON.stringify(previous[index]) !== JSON.stringify(turn)) {
        nodes[index * 2].replaceWith(userBubble(turn.user));
        nodes[index * 2 + 1].replaceWith(savedReply(turn, index));
      } else if (changedActivity.has(index)) {
        nodes[index * 2 + 1].replaceWith(savedReply(turn, index));
      }
    });
    while (nodes.length > currentTurns.length * 2) view.messages.lastElementChild.remove();
    view.messages.append(items);
    const summary = sessions.find((session) => session.id === selected);
    if (summary && currentTurns.length && !summary.firstMessage) {
      summary.firstMessage = currentTurns[0].user;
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
  renderLiveRuns(shownRuns);
  view.empty.hidden = Boolean(turnCount || shownRuns.length);
  const state = active.find((run) => run.status === "WAITING_FOR_APPROVAL") || active[0];
  const status = state ? runActivity(state) : "";
  if (view.runStatus.textContent !== status) view.runStatus.textContent = status;
  renderRouting(state);
  currentRun = (active.find((run) => run.status !== "QUEUED") || active[0])?.id || null;
  if (stoppingRun && !active.some((run) => run.id === stoppingRun)) stoppingRun = null;
  renderStop();
  if (firstRender || atEnd) scroll.scrollTop = view.empty.hidden ? scroll.scrollHeight : 0;
  if (turns && view.usageDialog.open) refreshUsage(firstRender && usageScope === "chat");
}

function hasCounts(totals) {
  return totals.streams > totals.streamsWithoutCounts;
}

function countLabel(count, singular, plural = `${singular}s`) {
  return `${numberFormat.format(count)} ${count === 1 ? singular : plural}`;
}

function renderUsage(summary) {
  const { totals, models, sessions, requests, requestsWithoutUsage, unreadableSessions } = summary;
  view.usageContext.textContent = usageScope === "chat" ? titleFor(selected) : countLabel(sessions, "saved chat");
  const partial = requestsWithoutUsage || unreadableSessions || totals.streamsWithoutCounts || totals.incompleteStreams;
  const showTokens = hasCounts(totals) || (requests === 0 && !unreadableSessions);
  const metrics = [
    [partial ? "Recorded tokens" : "Total tokens", totals.totalTokens, showTokens],
    ["Input tokens", totals.inputTokens, showTokens],
    ["Output tokens", totals.outputTokens, showTokens],
    ["Requests", requests, true],
  ];
  view.usageMetrics.replaceChildren(...metrics.map(([label, value, available]) => {
    const item = make("div", "usage-metric");
    item.append(make("dt", "", label), make("dd", "", available ? numberFormat.format(value) : "Unavailable"));
    return item;
  }));
  const notes = [];
  if (requestsWithoutUsage) notes.push(`${countLabel(requestsWithoutUsage, "request")} without a usage record.`);
  if (totals.streamsWithoutCounts) notes.push(`${countLabel(totals.streamsWithoutCounts, "stream")} without token counts.`);
  if (totals.incompleteStreams) notes.push(`${countLabel(totals.incompleteStreams, "incomplete stream")}.`);
  if (unreadableSessions) notes.push(`${countLabel(unreadableSessions, "saved chat")} could not be read.`);
  if (!requests && !unreadableSessions) notes.push("No completed requests yet.");
  showMessage(view.usageNotes, notes.join(" "));
  view.usageBreakdown.hidden = models.length === 0;
  view.usageModels.replaceChildren(...models.map(({ tier, model, totals }) => {
    const row = make("tr");
    const name = make("th");
    const reported = hasCounts(totals);
    const coverage = !reported ? "Unavailable" : totals.incompleteStreams || totals.streamsWithoutCounts
      ? "Partial" : "Reported";
    name.scope = "row";
    name.append(
      make("span", "usage-model-name", model || "Unknown model"),
      make("span", "usage-tier", tiers[tier]),
      make("span", "usage-model-meta", `${countLabel(totals.streams, "stream")} · ${coverage}`),
    );
    row.append(name);
    for (const count of [totals.inputTokens, totals.outputTokens, totals.totalTokens]) {
      row.append(make("td", "usage-number", reported ? numberFormat.format(count) : "—"));
    }
    row.append(make("td", "usage-wide usage-number", numberFormat.format(totals.streams)));
    row.append(make("td", "usage-wide usage-coverage", coverage));
    return row;
  }));
  view.usageReport.hidden = false;
}

async function refreshUsage(reset = false) {
  const expected = generation;
  const request = ++usageRequest;
  const session = usageScope === "chat" ? selected : null;
  if (reset) view.usageReport.hidden = true;
  if (usageScope === "chat" && !session) {
    showMessage(view.usageStatus, "Opening the chat…");
    return;
  }
  showMessage(view.usageStatus, "Loading token usage…");
  try {
    const summary = await api(session ? `/api/usage?session=${session}` : "/api/usage");
    if (request !== usageRequest || expected !== generation || !view.usageDialog.open) return;
    renderUsage(summary);
    showMessage(view.usageStatus);
  } catch (error) {
    if (request !== usageRequest || !view.usageDialog.open) return;
    failed(error, "Couldn’t load token usage. Use Refresh to try again.", expected, view.usageStatus);
  }
}

function setUsageScope(scope) {
  if (usageScope === scope) return;
  usageScope = scope;
  view.usageChat.setAttribute("aria-pressed", String(scope === "chat"));
  view.usageAll.setAttribute("aria-pressed", String(scope === "all"));
}

function openUsage(scope = usageScope) {
  setUsageScope(scope);
  if (!view.usageDialog.open) view.usageDialog.showModal();
  refreshUsage(true);
}

const verificationLabels = {
  RUNNING: "Running", PASSED: "Passed", FAILED: "Failed", TIMED_OUT: "Timed out", ERROR: "Couldn’t run",
};
let verificationReport;
let verificationSelection;
let verificationRenderKey;
let verificationTimer;
let verificationRequest = 0;
let verificationStarting = false;

function verificationDetails(title, text) {
  const details = make("details");
  details.append(make("summary", "", title), make("pre", "verification-output", text));
  return details;
}

function renderVerification() {
  const { project, command, unavailableReason, results } = verificationReport;
  const running = results[0]?.run.status === "RUNNING";
  view.verificationProject.textContent = project;
  view.verificationCommand.textContent = command;
  view.verificationCommand.hidden = Boolean(unavailableReason);
  view.verificationRun.disabled = Boolean(unavailableReason || running || verificationStarting);
  view.verificationRun.textContent = running || verificationStarting ? "Running…" : results.length ? "Run again" : "Run checks";
  view.verificationHistory.hidden = results.length < 2;

  const selected = results.find(({ run }) => run.id === verificationSelection) || results[0];
  const key = JSON.stringify([results.map(({ run }) => [run.id, run.status]), selected?.run.id, selected?.freshness]);
  if (key === verificationRenderKey) return;
  verificationRenderKey = key;
  view.verificationRuns.replaceChildren(...results.map(({ run }) => {
    const option = make("option", "", `${verificationLabels[run.status]} · ${new Date(run.startedAt).toLocaleString()}`);
    option.value = run.id;
    option.selected = run.id === selected?.run.id;
    return option;
  }));
  view.verificationResult.replaceChildren();
  if (!selected) return;
  const { run, freshness } = selected;
  view.verificationResult.dataset.status = freshness === "STALE" ? "STALE" : run.status;
  const label = freshness === "STALE" ? `${verificationLabels[run.status]} · Stale` : verificationLabels[run.status];
  view.verificationResult.append(make("h3", "", label));
  if (run.status === "RUNNING") return;
  if (freshness === "STALE" || freshness === "UNKNOWN") {
    view.verificationResult.append(make("p", "verification-meta", freshness === "STALE"
      ? "Maven source or build files changed during or after this run. Run the checks again for the current version."
      : "Couldn’t confirm that the current source matches this run."));
  }
  const elapsed = Math.max(0, Math.round((run.finishedAt - run.startedAt) / 1000));
  const metadata = [new Date(run.finishedAt).toLocaleString(), `${elapsed}s`];
  if (run.exitCode != null) metadata.push(`Exit ${run.exitCode}`);
  view.verificationResult.append(make("p", "verification-meta", metadata.join(" · ")));
  if (run.totals) {
    const { tests, failures, errors, skipped } = run.totals;
    view.verificationResult.append(make("p", "", [countLabel(tests, "test"), countLabel(failures, "failure"),
      countLabel(errors, "error"), `${numberFormat.format(skipped)} skipped`].join(" · ")));
  }
  const output = verificationDetails("Maven output", run.output || "Maven produced no output.");
  output.open = run.status !== "PASSED";
  view.verificationResult.append(verificationDetails("Git changes at start", run.changes || "Working tree was clean."));
  if (run.patch) view.verificationResult.append(verificationDetails("Tracked file diff", run.patch));
  view.verificationResult.append(output);
}

async function refreshVerification() {
  clearTimeout(verificationTimer);
  const expected = generation;
  const request = ++verificationRequest;
  try {
    const report = await api("/api/verification");
    if (request !== verificationRequest || expected !== generation || !view.verificationDialog.open) return;
    verificationReport = report;
    renderVerification();
    if (view.verificationStatus.dataset.source !== "start") {
      showMessage(view.verificationStatus, report.unavailableReason || "");
    }
  } catch (error) {
    if (request !== verificationRequest || !view.verificationDialog.open) return;
    failed(error, "Couldn’t load verification results. Retrying…", expected, view.verificationStatus);
  } finally {
    if (request === verificationRequest && expected === generation && view.verificationDialog.open) {
      verificationTimer = window.setTimeout(refreshVerification, 3000);
    }
  }
}

view.menuVerification.addEventListener("click", () => {
  toggleMenu(false, true);
  verificationReport = undefined;
  verificationSelection = undefined;
  verificationRenderKey = undefined;
  view.verificationProject.textContent = "";
  view.verificationCommand.hidden = view.verificationHistory.hidden = true;
  view.verificationResult.replaceChildren();
  view.verificationRun.disabled = true;
  view.verificationStatus.dataset.source = "report";
  showMessage(view.verificationStatus, "Loading checks…");
  view.verificationDialog.showModal();
  refreshVerification();
});
view.verificationDialog.addEventListener("close", () => {
  ++verificationRequest;
  clearTimeout(verificationTimer);
});
view.verificationRuns.addEventListener("change", () => {
  verificationSelection = view.verificationRuns.value;
  renderVerification();
});
view.verificationRun.addEventListener("click", async () => {
  if (verificationStarting || !verificationReport) return;
  const expected = generation;
  verificationStarting = true;
  verificationSelection = undefined;
  view.verificationStatus.dataset.source = "report";
  showMessage(view.verificationStatus);
  renderVerification();
  try {
    await api("/api/verification", { method: "POST" });
  } catch (error) {
    if (error.status !== 409 && view.verificationDialog.open) {
      view.verificationStatus.dataset.source = "start";
      failed(error, "Couldn’t start Maven verification. Try again.", expected, view.verificationStatus);
    }
  } finally {
    verificationStarting = false;
    if (expected === generation && view.verificationDialog.open) refreshVerification();
  }
});

function readDismissedApprovals() {
  try {
    const ids = JSON.parse(sessionStorage.getItem("modelflow.dismissedApprovals"));
    return new Set(Array.isArray(ids) ? ids : []);
  } catch {
    return new Set();
  }
}

function saveDismissedApprovals() {
  try {
    sessionStorage.setItem("modelflow.dismissedApprovals", JSON.stringify([...dismissedApprovals]));
  } catch {
    // The current page can still remember dismissals when storage is unavailable.
  }
}

function approvalButtons(id) {
  return [
    ["reject", "Reject", "decision reject"],
    ["approve", "Approve once", "primary decision"],
  ].map(([decision, label, style]) => {
    const button = make("button", style, label);
    button.type = "button";
    button.disabled = acting.has(id);
    button.addEventListener("click", () => answerApproval(id, decision));
    return button;
  });
}

function approvalExpiry(item) {
  const expires = new Date(item.expiresAt);
  return Number.isFinite(expires.getTime()) ? `Expires at ${timeFormat.format(expires)}` : "";
}

function approvalCard(item) {
  const card = make("article", "approval-card");
  const chat = make("button", "approval-chat", titleFor(item.sessionId));
  chat.type = "button";
  chat.addEventListener("click", () => {
    view.approvalDialog.close();
    chooseChat(item.sessionId);
  });
  const controls = make("div", "approval-buttons");
  controls.append(...approvalButtons(item.id));
  card.append(chat, make("pre", "approval-action", item.action));
  const expiry = approvalExpiry(item);
  if (expiry) card.append(make("p", "approval-expiry", expiry));
  card.append(controls);
  return card;
}

function renderApprovals() {
  const count = savedApprovals.length;
  for (const badge of [view.approvalCount, view.menuApprovalCount]) {
    badge.hidden = count === 0;
    badge.textContent = count > 99 ? "99+" : count;
  }
  view.approvals.setAttribute("aria-label", count ? `Approvals, ${count} pending` : "Approvals");
  view.noApprovals.hidden = count > 0;
  renderApprovalPopup();
  const key = JSON.stringify(savedApprovals.map((row) => [row, titleFor(row.sessionId), acting.has(row.id)]));
  if (key === approvalKey) return;
  approvalKey = key;
  view.approvalList.replaceChildren(...savedApprovals.map(approvalCard));
}

function renderApprovalPopup() {
  const item = view.approvalDialog.open ? null : (savedApprovals.find((approval) => approval.id === popupApproval)
    || savedApprovals.find((approval) => !dismissedApprovals.has(approval.id)));
  view.approvalPopup.hidden = !item;
  if (!item) {
    popupApproval = null;
    if (view.approvalPopupAction.textContent) {
      view.approvalPopupChat.textContent = "";
      view.approvalPopupAction.textContent = "";
      view.approvalPopupButtons.replaceChildren();
      showMessage(view.approvalPopupFeedback);
    }
    return;
  }
  if (popupApproval !== item.id) {
    popupApproval = item.id;
    view.approvalPopupAction.textContent = item.action;
    view.approvalPopupAction.scrollTop = 0;
    view.approvalPopupButtons.replaceChildren(...approvalButtons(item.id));
    showMessage(view.approvalPopupFeedback);
    view.approvalAnnouncement.textContent = "Approval requested. Review the popup or open Approvals.";
  }
  view.approvalPopupChat.textContent = [titleFor(item.sessionId), approvalExpiry(item)].filter(Boolean).join(" · ");
  for (const button of view.approvalPopupButtons.children) button.disabled = acting.has(item.id);
}

function dismissApprovalPopup() {
  if (!popupApproval) return;
  dismissedApprovals.add(popupApproval);
  popupApproval = null;
  saveDismissedApprovals();
  renderApprovalPopup();
  (view.approvalPopup.hidden ? view.approvals : view.dismissApproval).focus();
}

function openApprovals() {
  toggleMenu(false);
  showMessage(view.approvalFeedback);
  if (!view.approvalDialog.open) view.approvalDialog.showModal();
  renderApprovalPopup();
  scheduleRefresh(0);
}

async function answerApproval(id, decision) {
  if (acting.has(id)) return;
  acting.add(id);
  renderApprovals();
  const inDialog = view.approvalDialog.open;
  const feedback = inDialog ? view.approvalFeedback : view.approvalPopupFeedback;
  showMessage(feedback);
  const expected = generation;
  try {
    await api(`/api/approvals/${id}/decision`, { method: "POST", data: { decision } });
    if (expected !== generation) return;
    workspaceRequest++;
    savedApprovals = savedApprovals.filter((item) => item.id !== id);
    const message = decision === "approve" ? "Approved." : "Rejected.";
    if (inDialog) showMessage(feedback, message);
    else view.approvalAnnouncement.textContent = message;
  } catch (error) {
    if (expected !== generation) return;
    if (error.status === 404 || error.status === 409) {
      workspaceRequest++;
      savedApprovals = savedApprovals.filter((item) => item.id !== id);
      const message = "This request has already been handled or expired.";
      if (inDialog) showMessage(feedback, message);
      else view.approvalAnnouncement.textContent = message;
    } else {
      failed(error, "Couldn’t confirm the decision. Check whether the request is still pending.", expected,
        inDialog || popupApproval === id ? feedback : view.workspaceStatus);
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
    if (commandCatalog === null) work.push(refreshCommands(expected));
    if (view.imageGallery.open) work.push(refreshImages(expected));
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

function imageCard(filename, description = "Generated image") {
  const url = `/api/images/${encodeURIComponent(filename)}`;
  const card = make("figure", "generated-image");
  card.dataset.filename = filename;
  const preview = make("img");
  preview.src = url;
  preview.alt = description;
  preview.loading = "lazy";
  const download = make("a", "", "Download PNG");
  download.href = `${url}?download=true`;
  download.download = filename;
  card.append(preview, download);
  return card;
}

async function refreshImages(expected) {
  try {
    const images = await api("/api/images");
    if (expected !== generation || !view.imageGallery.open) return;
    showMessage(view.imageGalleryStatus, images.length ? "" : "No images generated yet.");
    if (images.length === view.generatedImages.children.length
        && images.every((name, index) => name === view.generatedImages.children[index].dataset.filename)) return;
    view.generatedImages.replaceChildren(...images.map((filename) => imageCard(filename)));
  } catch (error) {
    if (view.imageGallery.open) failed(error, "Couldn’t load generated images.", expected, view.imageGalleryStatus);
  }
}

function openImageGallery() {
  if (!view.imageGallery.open) view.imageGallery.showModal();
  showMessage(view.imageGalleryStatus, "Loading images…");
  scheduleRefresh(0);
}

async function refreshCommands(expected) {
  const catalog = await api("/api/workspace/commands");
  if (expected !== generation) return;
  commandCatalog = catalog;
  renderCommandPicker();
}

function requestRefresh() {
  lastSessionRefresh = 0;
  scheduleRefresh(0);
}

async function changeChat(id) {
  if (changingSession) return;
  const expected = generation;
  changingSession = true;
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
    updateComposer();
    if (expected === generation) requestRefresh();
  }
}

function chooseChat(id) {
  if (id === selected) selectChat(id, true);
  else changeChat(id);
}

function confirmChatDeletion(id) {
  if (view.deleteChatDialog.open) return;
  chatToDelete = id;
  view.deleteChatDescription.textContent = `“${titleFor(id)}” will be permanently removed from your chat history.`;
  showMessage(view.deleteChatError);
  view.deleteChatDialog.showModal();
}

async function deleteChat(event) {
  event.preventDefault();
  if (!chatToDelete || view.confirmDeleteChat.disabled) return;
  const id = chatToDelete;
  const expected = generation;
  view.confirmDeleteChat.disabled = true;
  view.cancelDeleteChat.disabled = true;
  view.confirmDeleteChat.textContent = "Deleting…";
  showMessage(view.deleteChatError);
  try {
    await api(`/api/sessions/${id}`, { method: "DELETE" });
    if (expected !== generation) return;
    sessionRequest++;
    workspaceRequest++;
    sessions = sessions.filter((session) => session.id !== id);
    view.deleteChatDialog.close();
    if (selected === id) {
      view.message.value = "";
      selectChat(null, true);
    } else {
      renderSidebar();
      const selectedChat = view.sessionList.querySelector('[aria-current="true"]');
      (selectedChat?.getClientRects().length ? selectedChat : view.topNewChat).focus();
    }
    drafts.delete(id);
    setWorkspaceStatus("Chat deleted.");
    requestRefresh();
  } catch (error) {
    const message = error.status === 409 ? "Wait for this chat’s requests to finish or stop them first."
      : error.status === 404 ? "This chat is no longer available."
      : "Couldn’t delete the chat. Try again when ModelFlow is reachable.";
    failed(error, message, expected, view.deleteChatError);
    if (error.status === 404 && expected === generation) requestRefresh();
  } finally {
    view.confirmDeleteChat.disabled = false;
    view.cancelDeleteChat.disabled = false;
    view.confirmDeleteChat.textContent = "Delete chat";
  }
}

function postMessage(sessionId, message) {
  return api(`/api/sessions/${sessionId}/messages`, {
    method: "POST",
    data: { message, localThinking: view.localThinking.checked },
  });
}

function openCommandDialog(result) {
  const help = result.action === "HELP";
  view.commandTitle.textContent = help ? "Slash commands" : "Saved chats";
  const items = help ? (commandCatalog || []).map(commandRow) : result.sessions.map((session) => {
    const firstLine = session.firstMessage.trim().split(/\r?\n/, 1)[0] || "New chat";
    const button = make("button", "command-row history-row");
    button.type = "button";
    const date = new Date(session.updatedAt);
    const dateLabel = Number.isFinite(date.getTime()) ? ` · ${dateFormat.format(date)} ${timeFormat.format(date)}` : "";
    button.append(make("strong", "", firstLine), make("span", "", session.id + dateLabel));
    button.addEventListener("click", () => {
      view.commandDialog.close();
      chooseChat(session.id);
    });
    return button;
  });
  if (!items.length) items.push(make("p", "command-empty", help ? "No commands available." : "No saved chats yet."));
  view.commandContent.replaceChildren(...items);
  view.commandDialog.showModal();
}

function stopSpeaking() {
  if (speakReplies) window.speechSynthesis.cancel();
}

function toggleSpeaking() {
  if (!window.speechSynthesis || typeof SpeechSynthesisUtterance !== "function") {
    setWorkspaceStatus("Read-aloud is unavailable in this browser.", true);
    return;
  }
  stopSpeaking();
  speakReplies = !speakReplies;
  setWorkspaceStatus(`Browser read-aloud is ${speakReplies ? "on" : "off"}.`);
}

function discardVoiceCapture() {
  const capture = voiceCapture;
  voiceCapture = null;
  if (capture?.recorder?.state === "recording") capture.recorder.stop();
  capture?.stream?.getTracks().forEach((track) => track.stop());
}

async function transcribeVoice(capture) {
  capture.stream.getTracks().forEach((track) => track.stop());
  if (voiceCapture !== capture) return;
  updateComposer();
  const audio = new Blob(capture.chunks, { type: capture.recorder.mimeType || capture.format });
  if (!audio.size || audio.size > recordingLimit) {
    discardVoiceCapture();
    updateComposer();
    setWorkspaceStatus(audio.size ? "The recording is too large. Try a shorter message." : "No audio was recorded.", true);
    return;
  }
  setWorkspaceStatus("Transcribing…");
  try {
    const { text } = await api("/api/workspace/voice", { method: "POST", body: audio, timeoutMs: 60000 });
    if (voiceCapture !== capture) return;
    if (!text?.trim()) {
      setWorkspaceStatus("No speech detected.");
      return;
    }
    await postMessage(capture.sessionId, text);
    if (voiceCapture === capture) setWorkspaceStatus("");
  } catch (error) {
    if (voiceCapture === capture) {
      failed(error, "Couldn’t transcribe or send the recording.", capture.generation);
    }
  } finally {
    if (voiceCapture === capture) {
      discardVoiceCapture();
      updateComposer();
      requestRefresh();
    }
  }
}

async function startListening(sessionId) {
  if (!connected || sessionId !== selected || voiceCapture) return;
  closeCommandPicker();
  const format = typeof MediaRecorder === "function"
    ? recordingFormats.find((type) => MediaRecorder.isTypeSupported(type)) : null;
  if (!navigator.mediaDevices?.getUserMedia || !format) {
    setWorkspaceStatus("Microphone recording is unavailable in this browser. Open ModelFlow over HTTPS.", true);
    return;
  }
  const capture = { sessionId, generation, format, bytes: 0, chunks: [] };
  voiceCapture = capture;
  updateComposer();
  setWorkspaceStatus("Requesting microphone access…");
  try {
    capture.stream = await navigator.mediaDevices.getUserMedia({ audio: true });
    if (voiceCapture !== capture) {
      capture.stream.getTracks().forEach((track) => track.stop());
      return;
    }
    capture.recorder = new MediaRecorder(capture.stream, { mimeType: format });
    capture.recorder.addEventListener("dataavailable", (event) => {
      capture.chunks.push(event.data);
      capture.bytes += event.data.size;
      if (capture.bytes >= recordingLimit && capture.recorder.state === "recording") capture.recorder.stop();
    });
    capture.recorder.addEventListener("stop", () => transcribeVoice(capture), { once: true });
    capture.recorder.addEventListener("error", () => {
      if (voiceCapture !== capture) return;
      discardVoiceCapture();
      updateComposer();
      setWorkspaceStatus("Microphone recording couldn’t continue.", true);
    }, { once: true });
    capture.recorder.start(1000);
    updateComposer();
    setWorkspaceStatus("Recording… press Enter or tap Stop recording.");
    view.stopRecording.focus();
  } catch (error) {
    if (voiceCapture !== capture) return;
    discardVoiceCapture();
    updateComposer();
    setWorkspaceStatus(error.name === "NotAllowedError"
      ? "Allow microphone access to record a voice message." : "Couldn’t start microphone recording.", true);
  }
}

async function runCommand(result, sessionId) {
  switch (result.action) {
    case "MESSAGE":
      setWorkspaceStatus(result.message);
      break;
    case "SESSION":
      workspaceRequest++;
      selectChat(result.sessionId, true);
      view.message.focus();
      break;
    case "DELETE":
      confirmChatDeletion(result.sessionId);
      break;
    case "HISTORY":
    case "HELP":
      openCommandDialog(result);
      break;
    case "USAGE":
    case "USAGE_ALL":
      openUsage(result.action === "USAGE" ? "chat" : "all");
      break;
    case "DIFF": {
      const latest = [...view.transcript.querySelectorAll(".diff-card")].at(-1);
      if (latest) {
        latest.open = true;
        latest.querySelector("summary").focus();
        latest.scrollIntoView({ block: "nearest" });
      } else {
        setWorkspaceStatus("No file changes in this chat.");
      }
      break;
    }
    case "LISTEN":
      if (selected === sessionId) startListening(sessionId);
      break;
    case "SPEAK":
      toggleSpeaking();
      break;
    case "EXIT":
      await signOut();
      break;
  }
}

async function sendMessage(event) {
  event.preventDefault();
  if (view.send.disabled) return;
  const text = view.message.value.trim();
  if (!text) return;
  const command = text.startsWith("/") ? text : imageMode ? `/image ${text}` : null;
  const expected = generation;
  const sessionId = selected;
  sending = true;
  closeCommandPicker();
  updateComposer();
  setWorkspaceStatus("");
  try {
    const result = command ? await api("/api/workspace/commands", {
      method: "POST",
      data: { command, sessionId, localThinking: view.localThinking.checked },
    }) : await postMessage(sessionId, text);
    if (expected !== generation) return;
    if (result?.action === "ERROR") {
      setWorkspaceStatus(result.message, true);
      return;
    }
    if (selected === sessionId && view.message.value.trim() === text) view.message.value = "";
    if (drafts.get(sessionId)?.trim() === text) drafts.delete(sessionId);
    if (command) await runCommand(result, sessionId);
  } catch (error) {
    failed(error, command ? "Couldn’t confirm that the command ran."
      : "Couldn’t confirm the send. Check the conversation before sending again.", expected);
  } finally {
    sending = false;
    updateComposer();
    if (expected === generation) requestRefresh();
  }
}

async function stopRun() {
  const id = currentRun;
  if (!id || stoppingRun === id) return;
  const expected = generation;
  stoppingRun = id;
  renderStop();
  try {
    await api(`/api/runs/${id}/cancel`, { method: "POST" });
  } catch (error) {
    if (error.status !== 409 && error.status !== 404 && expected === generation) {
      if (stoppingRun === id) stoppingRun = null;
      failed(error, "Couldn’t stop the request.", expected);
      renderStop();
    }
  } finally {
    if (expected === generation) scheduleRefresh(0);
  }
}

function setPairMethod(useToken) {
  view.pin.value = view.token.value = "";
  view.pin.hidden = view.pin.disabled = view.pinLabel.hidden = useToken;
  view.token.hidden = view.token.disabled = view.tokenLabel.hidden = !useToken;
  view.pairHint.textContent = useToken
    ? "Enter the access token configured for ModelFlow on your Mac."
    : "Enter the four-digit PIN from Terminal. Run /browser-connect to show it again.";
  view.pairSwitch.textContent = useToken ? "Use browser PIN instead" : "Use access token instead";
  showMessage(view.pairError);
}

view.pairSwitch.addEventListener("click", () => {
  const useToken = view.token.disabled;
  setPairMethod(useToken);
  (useToken ? view.token : view.pin).focus();
});

view.pair.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (view.pairSubmit.disabled) return;
  const useToken = !view.token.disabled;
  const input = useToken ? view.token : view.pin;
  const credential = input.value.trim();
  if (!credential) return;
  view.pairSubmit.disabled = view.pairSwitch.disabled = true;
  showMessage(view.pairError);
  let sessionCreated = false;
  try {
    if (useToken) {
      await api("/api/auth/session", { method: "POST", token: credential });
    } else {
      await api("/api/auth/session/pin", { method: "POST", data: { pin: credential } });
    }
    sessionCreated = true;
    await api("/api/auth/session");
    setConnected(true);
  } catch (error) {
    let message = "Can’t connect to ModelFlow. Check that your Mac is running and try again.";
    if (error.status === 401) {
      message = sessionCreated ? "The browser couldn’t keep the session. Open ModelFlow at its private HTTPS address."
        : useToken ? "Check the access token configured on your Mac."
          : "That PIN didn’t match. Check the four digits in Terminal.";
    } else if (error.status === 410) {
      message = "This PIN has already been used. Run /browser-connect refresh in Terminal for a new one.";
    } else if (error.status === 429) {
      message = "Too many PIN attempts. Run /browser-connect refresh in Terminal for a new one.";
    }
    showMessage(view.pairError, message, true);
    input.focus();
  } finally {
    input.value = "";
    view.pairSubmit.disabled = view.pairSwitch.disabled = false;
  }
});

async function signOut() {
  const expected = generation;
  try {
    await api("/api/auth/session", { method: "DELETE" });
    if (expected === generation) {
      rememberSelection(null);
      setConnected(false);
    }
  } catch (error) {
    failed(error, "Couldn’t sign out. Try again when ModelFlow is reachable.", expected);
  }
}
view.menuToggle.addEventListener("click", () => toggleMenu(view.menu.hidden, true));
byId("menu-images").addEventListener("click", () => {
  toggleMenu(false, true);
  openImageGallery();
});
byId("sidebar-images").addEventListener("click", openImageGallery);
view.generateImage.addEventListener("click", () => {
  view.imageGallery.close();
  toggleChats(false);
  imageMode = true;
  updateComposer();
  view.message.focus();
});
view.imageMode.addEventListener("click", () => {
  imageMode = !imageMode;
  updateComposer();
  view.message.focus();
});
view.signOut.addEventListener("click", () => {
  toggleMenu(false, true);
  signOut();
});
view.chats.addEventListener("click", () => {
  toggleMenu(false);
  toggleChats(true);
  (view.sessionList.querySelector('[aria-current="true"]') || view.newChat).focus();
});
view.backToChat.addEventListener("click", () => {
  toggleChats(false);
  view.title.focus();
});
view.newChat.addEventListener("click", () => changeChat());
view.topNewChat.addEventListener("click", () => changeChat());
view.deleteChatForm.addEventListener("submit", deleteChat);
view.cancelDeleteChat.addEventListener("click", () => view.deleteChatDialog.close());
view.deleteChatDialog.addEventListener("cancel", (event) => {
  if (view.confirmDeleteChat.disabled) event.preventDefault();
});
view.deleteChatDialog.addEventListener("close", () => {
  if (!view.deleteChatDialog.open) chatToDelete = null;
});
view.showCommands.addEventListener("click", async () => {
  const expected = generation;
  try {
    if (!commandCatalog) await refreshCommands(expected);
    if (expected === generation && !view.commandDialog.open) openCommandDialog({ action: "HELP" });
  } catch (error) {
    failed(error, "Couldn’t load the commands.", expected);
  }
});
view.promptStarters.addEventListener("click", (event) => {
  const starter = event.target.closest("[data-prompt]");
  if (!starter || starter.disabled) return;
  const draft = view.message.value;
  view.message.value = draft.trim() ? `${draft}\n\n${starter.dataset.prompt}` : starter.dataset.prompt;
  closeCommandPicker();
  view.message.focus();
});
view.composer.addEventListener("submit", sendMessage);
view.message.addEventListener("input", () => {
  commandsDismissed = false;
  renderCommandPicker();
});
view.message.addEventListener("keydown", handleComposerKey);
view.startRecording.addEventListener("click", () => startListening(selected));
view.stopRecording.addEventListener("click", () => {
  if (voiceCapture?.recorder?.state === "recording") {
    voiceCapture.recorder.stop();
    view.message.focus();
  }
});
document.addEventListener("pointerdown", (event) => {
  if (!view.commandPicker.hidden && !view.composer.contains(event.target)) closeCommandPicker();
  if (!view.modelOptions.hidden && !view.modelControl.contains(event.target)) setModelOptions(false);
  if (!view.menu.hidden && !view.menu.contains(event.target) && !view.menuToggle.contains(event.target)) {
    toggleMenu(false);
  }
});
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && !event.defaultPrevented && !view.menu.hidden) {
    event.preventDefault();
    toggleMenu(false, true);
  }
});
window.addEventListener("pagehide", () => {
  discardVoiceCapture();
  stopSpeaking();
  updateComposer();
});
view.localThinking.addEventListener("change", () => { localThinking = view.localThinking.checked; });
view.modelPicker.addEventListener("click", () => setModelOptions(view.modelOptions.hidden));
view.modelControl.addEventListener("keydown", handleModelKeys);
view.modelOptions.addEventListener("click", (event) => {
  const option = event.target.closest("[data-model]");
  if (option) selectModel(option.dataset.model || null);
});
view.stop.addEventListener("click", stopRun);
view.usage.addEventListener("click", () => openUsage());
view.usageChat.addEventListener("click", () => openUsage("chat"));
view.usageAll.addEventListener("click", () => openUsage("all"));
view.usageRefresh.addEventListener("click", () => refreshUsage());
view.approvals.addEventListener("click", openApprovals);
view.menuApprovals.addEventListener("click", openApprovals);
view.approvalDialog.addEventListener("close", () => {
  renderApprovalPopup();
  if (connected && document.activeElement === document.body) view.approvals.focus();
});
view.dismissApproval.addEventListener("click", dismissApprovalPopup);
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
