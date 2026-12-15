"use strict";

const token = document.querySelector("#token");
const prompt = document.querySelector("#prompt");
const messages = document.querySelector("#messages");
const steps = document.querySelector("#steps");
const stats = document.querySelector("#stats");
const status = document.querySelector("#message-status");
const send = document.querySelector("#send");
const cancel = document.querySelector("#cancel");
const reset = document.querySelector("#new-chat");
const placeholder = document.querySelector("#steps-placeholder");

const tools = {
    search_shops: "搜索商铺",
    get_shop_detail: "查询商铺详情",
    get_shop_reviews: "读取探店笔记与评论",
    get_available_vouchers: "查询可用优惠券"
};
const toolStates = {
    OK: "完成", EMPTY: "无匹配数据", FORBIDDEN: "已拒绝", INVALID_ARGUMENTS: "参数有误",
    FAILURE: "查询失败", TIMEOUT: "已超时", BUSY: "繁忙"
};
let sessionId;
let active;
let sessionToken;

document.querySelectorAll("[data-example]").forEach(button => {
    button.addEventListener("click", () => {
        prompt.value = button.textContent.trim();
        prompt.focus();
    });
});

function clearSession() {
    sessionId = undefined;
    messages.replaceChildren();
    steps.replaceChildren();
    stats.replaceChildren();
    stats.hidden = true;
    placeholder.hidden = false;
    status.textContent = "";
}

reset.addEventListener("click", () => {
    clearSession();
    prompt.focus();
});
cancel.addEventListener("click", () => active?.abort());

document.querySelector("#composer").addEventListener("submit", async event => {
    event.preventDefault();
    const question = prompt.value.trim();
    const credential = token.value.trim();
    if (active || !question) return;
    if (!credential) {
        status.textContent = "请填写登录 Token。";
        token.focus();
        return;
    }
    if (credential !== sessionToken) {
        clearSession();
        sessionToken = credential;
    }
    const stream = new AbortController();
    active = stream;
    send.disabled = reset.disabled = token.disabled = true;
    cancel.hidden = false;
    steps.replaceChildren();
    stats.replaceChildren();
    stats.hidden = true;
    placeholder.hidden = false;
    status.textContent = "正在查询";
    note("你", question, "user");
    prompt.value = "";
    const output = note("LocalMind", "");
    const ongoing = new Map();

    try {
        const response = await fetch("/agent/stream", {
            method: "POST",
            headers: {"Content-Type": "application/json", "Authorization": credential},
            body: JSON.stringify({message: question, sessionId}),
            signal: stream.signal
        });
        if (!response.ok) {
            const detail = await response.json().catch(() => ({}));
            throw new Error(detail.error || (response.status === 401 ? "Token 已失效，请重新登录。" : "请求失败，请重试。"));
        }
        let completed = false;
        await readEvents(response.body, (name, data) => {
            if (name === "start") sessionId = data.sessionId;
            if (name === "text") output.append(document.createTextNode(data.text));
            if (name === "done") {
                completed = true;
                output.textContent = data.text;
                showStats(data);
            }
            if (name === "error") throw new Error(data.error);
            if (name === "tool_started") {
                const line = document.createElement("li");
                line.textContent = (tools[data.tool] || "工具校验") + "，查询中";
                ongoing.set(data.tool, line);
                steps.append(line);
                placeholder.hidden = true;
            }
            if (name === "tool_finished") {
                const line = ongoing.get(data.tool);
                if (line) line.textContent = (tools[data.tool] || "工具校验") + "，" + (toolStates[data.status] || data.status);
            }
        });
        if (!completed) throw new Error("连接提前结束，请重试。");
        status.textContent = "";
    } catch (error) {
        status.textContent = error.name === "AbortError" ? "已停止查询" : error.message;
        if (!output.textContent) output.closest(".bubble").remove();
        prompt.value = question;
    } finally {
        active = undefined;
        send.disabled = reset.disabled = token.disabled = false;
        cancel.hidden = true;
    }
});

function note(label, text, kind) {
    const bubble = document.createElement("article");
    bubble.className = kind ? "bubble " + kind : "bubble";
    const author = document.createElement("strong");
    author.textContent = label;
    const contents = document.createElement("p");
    contents.textContent = text;
    bubble.append(author, contents);
    messages.append(bubble);
    return contents;
}

function showStats(data) {
    const info = [["调用步数", data.steps], ["服务端耗时", data.elapsedMs + " ms"], ["Trace ID", data.traceId]];
    if (data.inputTokens != null || data.outputTokens != null) {
        info.splice(2, 0, ["Token 输入 / 输出", (data.inputTokens ?? "未知") + " / " + (data.outputTokens ?? "未知")]);
    }
    for (const [label, value] of info) {
        const title = document.createElement("dt");
        const result = document.createElement("dd");
        title.textContent = label;
        result.textContent = value;
        stats.append(title, result);
    }
    stats.hidden = false;
}

async function readEvents(body, receive) {
    if (!body) throw new Error("浏览器无法读取流式响应。");
    const reader = body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    try {
        while (true) {
            const {done, value} = await reader.read();
            buffer += done ? decoder.decode() : decoder.decode(value, {stream: true});
            const events = buffer.split(/\r?\n\r?\n/);
            buffer = events.pop();
            for (const block of events) {
                let name = "message";
                const data = [];
                for (const line of block.split(/\r?\n/)) {
                    if (line.startsWith("event:")) name = line.slice(6).trim();
                    if (line.startsWith("data:")) data.push(line.slice(5).trimStart());
                }
                if (data.length) receive(name, JSON.parse(data.join("\n")));
            }
            if (done) break;
        }
    } finally {
        await reader.cancel().catch(() => {});
        reader.releaseLock();
    }
}
