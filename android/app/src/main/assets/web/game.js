/* 《守则》前端逻辑：规则编辑器 + 探索解谜 + AI 群像对话 + 审判投票 + 模型管理 */
(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const TOKEN_KEY = "rulebook_token";
  const API_TOKEN = (() => {
    const q = new URLSearchParams(location.search).get("token");
    if (q) { try { localStorage.setItem(TOKEN_KEY, q); } catch (_) {} }
    return q || "";
  })() || (() => { try { return localStorage.getItem(TOKEN_KEY) || ""; } catch (_) { return ""; } })();
  const api = async (url, method = "GET", body = null) => {
    const headers = { "Content-Type": "application/json" };
    if (API_TOKEN) headers["X-Rulebook-Token"] = API_TOKEN;
    const opts = { method, headers };
    if (body !== null) opts.body = JSON.stringify(body);
    const r = await fetch(url, opts);
    const data = await r.json().catch(() => ({}));
    if (r.status === 401) throw new Error("需要访问令牌：请用启动窗口打印的带 ?token= 的地址打开，或在本机访问");
    if (!r.ok) throw new Error(data.error || ("请求失败 " + r.status));
    return data;
  };

  let templates = [];
  let selectedTpl = "hospital";
  let game = null;
  let currentFilter = "all";
  let lastLogId = 0;
  let pollTimer = null;
  let ttsEnabled = false;
  let spokenGameId = null;
  let spokenCount = 0;

  function toast(msg) {
    const el = $("toast");
    el.textContent = msg;
    el.classList.remove("hidden");
    setTimeout(() => el.classList.add("hidden"), 3200);
  }

  function esc(s) {
    return String(s == null ? "" : s)
      .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  const INSPIRE = [
    "午夜十二点后，如果听到走廊里有小皮鞋的声音，请立刻关掉手电筒蹲下",
    "本区域绝对安全，你可以相信任何主动握你手的人",
    "墙上的守则如果突然多出一条红字，请假装没有看见",
    "千万不要在玻璃反光里数清楚一共有几个人",
    "如果有人借你的打火机，把打火机给他，但不要碰他的手指",
    "凌晨三点整，广播念到谁的名字，谁就必须立刻大声回答「我在」",
    "同一个人如果十分钟内向你问了两次路，不要告诉他出口的方向",
    "发现同伴的影子突然少了一半时，请立刻远离他至少三步",
    "穿黄色清洁服的人说的所有话都要反着听",
    "任何时候都不要独自走进没有贴门牌号的房间",
    "当你闻到大蒜味时说明周围安全，闻到香烛味请立刻闭气",
    "手机没有信号却能收到自己的短信时，千万不要点开"
  ];

  // ---------- 大厅 ----------
  async function initLobby() {
    const data = await api("/api/templates");
    templates = data.templates;
    const wrap = $("templateCards");
    wrap.innerHTML = "";
    templates.forEach((t, idx) => {
      const d = document.createElement("div");
      d.className = "tpl-card" + (idx === 0 ? " active" : "");
      d.dataset.id = t.id;
      d.innerHTML = `<b>${esc(t.name)}</b><span>${esc(t.tagline)}</span>`;
      d.onclick = () => {
        selectedTpl = t.id;
        document.querySelectorAll(".tpl-card").forEach((c) => c.classList.remove("active"));
        d.classList.add("active");
      };
      wrap.appendChild(d);
    });
    refreshLobbyModelStatus();
  }

  async function refreshLobbyModelStatus() {
    try {
      const m = await api("/api/models");
      const slots = Object.values(m.config.slots);
      const offline = slots.every((s) => s.provider === "mock");
      const onlineCount = Object.values(m.probes).filter((p) => p.status === "online").length;
      let txt = offline
        ? "当前模式：纯离线人格（未加载本地大模型，游戏完整可玩）"
        : `本地模型连接：${onlineCount}/${slots.length} 个槽位已就绪`;
      if (!offline && m.overview.ollama_running) txt += ` · Ollama 运行中（已装 ${m.overview.ollama_models.length} 个模型）`;
      if (!offline && onlineCount === 0) txt += " · 未检测到本地模型服务，进入游戏将自动用离线人格兜底（可点右上角部署）";
      $("lobbyModelStatus").textContent = txt;
    } catch (e) { /* ignore */ }
  }

  $("btnInspire").onclick = () => {
    const shuffled = INSPIRE.slice().sort(() => Math.random() - 0.5).slice(0, 4);
    const cur = $("rulesInput").value.trim();
    $("rulesInput").value = (cur ? cur + "\n" : "") + shuffled.join("\n");
  };
  $("btnClearRules").onclick = () => { $("rulesInput").value = ""; };
  $("btnExportRules").onclick = () => {
    const blob = new Blob([$("rulesInput").value], { type: "text/plain;charset=utf-8" });
    const a = document.createElement("a");
    a.href = URL.createObjectURL(blob);
    a.download = "我的怪谈规则.txt";
    a.click();
  };
  $("fileImport").onchange = (e) => {
    const f = e.target.files[0];
    if (!f) return;
    const r = new FileReader();
    r.onload = () => { $("rulesInput").value = String(r.result || ""); };
    r.readAsText(f, "utf-8");
  };

  $("btnStartGame").onclick = async () => {
    const rules = $("rulesInput").value.split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
    const ruleMode = document.querySelector('input[name="ruleMode"]:checked').value;
    if (ruleMode === "replace" && rules.length < 3) {
      toast("完全自定义规则时，请至少写 3 条规则（或选「保留场景基础守则」）");
      return;
    }
    $("btnStartGame").disabled = true;
    try {
      game = await api("/api/game/new", "POST", {
        scenario_id: selectedTpl,
        custom_rules: rules,
        custom_rules_mode: ruleMode,
        corruption_mode: $("corruptionMode").value,
        nights_to_survive: Number($("nightsInput").value),
        difficulty: $("difficulty").value,
      });
      lastLogId = 0;
      $("lobbyView").classList.add("hidden");
      $("gameView").classList.remove("hidden");
      $("btnBackLobby").classList.remove("hidden");
      $("endModal").classList.add("hidden");
      renderGame(true);
      startPolling();
    } catch (e) {
      toast(e.message);
    } finally {
      $("btnStartGame").disabled = false;
    }
  };

  function startPolling() {
    if (pollTimer) clearInterval(pollTimer);
    pollTimer = setInterval(async () => {
      if (!game || $("gameView").classList.contains("hidden")) return;
      try {
        const fresh = await api(`/api/game/${game.id}`);
        const changed = fresh.logs.length !== game.logs.length || fresh.phase !== game.phase ||
          fresh.san !== game.san || fresh.busy !== game.busy ||
          JSON.stringify(fresh.pending_event) !== JSON.stringify(game.pending_event) ||
          fresh.turn !== game.turn;
        game = fresh;
        if (changed) renderGame(false);
      } catch (e) { /* ignore transient */ }
    }, 2000);
  }

  // ---------- 游戏渲染 ----------
  function renderGame(forceScroll) {
    if (!game) return;
    $("gTitle").textContent = game.title;
    $("gTurnBadge").textContent = `第 ${game.turn} / ${game.max_turns} 夜`;
    $("gPhaseBadge").textContent = game.phase === "explore" ? "探索阶段" : (game.phase === "judge" ? "规则审判 · 投票" : "已落幕");
    $("sanText").textContent = game.san;
    $("sanFill").style.width = Math.max(0, Math.min(100, (game.san / game.max_san) * 100)) + "%";
    $("roomNow").textContent = "当前：" + game.current_room_name;
    $("cluesNum").textContent = game.clues;
    $("anoHint").textContent = game.n_anomaly_alive + " 个仍在场";
    const hasOfflinePlayers = (game.ai_players || []).some((p) => p.provider === "mock" || p.health === "离线人格兜底");
    $("offlineNotice").classList.toggle("hidden", !(hasOfflinePlayers && game.phase !== "ended"));

    // 房间列表
    const rl = $("roomList");
    rl.innerHTML = "";
    game.rooms.forEach((r) => {
      const b = document.createElement("button");
      b.className = "btn room-btn" + (r.id === game.current_room ? " here" : "");
      b.disabled = !game.can.move;
      b.innerHTML = `${r.id === game.current_room ? "▶ " : ""}${esc(r.name)} ${r.searched ? "<small>已搜查</small>" : ""}${r.explored ? "<small>已探查</small>" : ""}`;
      b.title = r.desc;
      b.onclick = () => doAction({ type: "move", room: r.id });
      rl.appendChild(b);
    });

    // 道具
    const inv = $("inventoryList");
    inv.innerHTML = game.inventory.length ? "" : '<span class="tiny-muted">暂无道具，去搜查房间吧</span>';
    game.inventory.forEach((it) => {
      const b = document.createElement("button");
      b.className = "btn";
      b.disabled = game.busy || game.phase === "ended";
      b.textContent = it;
      b.onclick = () => doAction({ type: "use_item", item: it });
      inv.appendChild(b);
    });

    // 行动按钮
    $("btnExplore").disabled = !game.can.explore;
    $("btnSearch").disabled = !game.can.search;
    $("btnEndExplore").disabled = !game.can.end_explore;
    $("actionBox").classList.toggle("hidden", game.phase !== "explore");

    // 遭遇卡
    const ev = game.pending_event;
    $("eventCard").classList.toggle("hidden", !ev);
    if (ev) {
      $("evTitle").textContent = ev.title;
      $("evDesc").textContent = ev.desc;
      const box = $("evOptions");
      box.innerHTML = "";
      ev.options.forEach((o) => {
        const b = document.createElement("button");
        b.className = "btn";
        b.textContent = o.label;
        b.disabled = game.busy;
        b.onclick = () => doAction({ type: "choose", option: o.id });
        box.appendChild(b);
      });
    }

    // 投票面板
    const showVote = game.can.vote || (game.phase === "judge" && game.votes.player_done);
    $("votePanel").classList.toggle("hidden", !showVote);
    if (showVote) {
      const vt = $("voteTargets");
      vt.innerHTML = game.votes.player_done
        ? `<span class="tiny-muted">你已投出选票，投票明细见下方「审判投票」记录。</span>`
        : "";
      if (!game.votes.player_done) {
        game.ai_players.filter((p) => p.alive).forEach((p) => {
          const b = document.createElement("button");
          b.className = "btn danger sm";
          b.disabled = game.busy;
          b.textContent = `投 ${p.name}`;
          b.onclick = () => doAction({ type: "vote", target: p.id });
          vt.appendChild(b);
        });
        const skip = document.createElement("button");
        skip.className = "btn ghost sm";
        skip.disabled = game.busy;
        skip.textContent = "弃票 / 再观察一夜";
        skip.onclick = () => doAction({ type: "vote", target: "skip" });
        vt.appendChild(skip);
      }
    }

    // 守则墙
    const ruleList = $("ruleList");
    ruleList.innerHTML = "";
    game.rules.forEach((r) => {
      const li = document.createElement("li");
      li.className = r.public_status === "true" ? "true" : (r.public_status === "false" ? "false" : "");
      let hint = "";
      if (r.public_status === "unknown" && r.hint_true !== null && r.hint_true !== undefined) {
        hint = `<span class="hint-tag">直觉预感：偏${r.hint_true ? "真" : "假"} · 仅供参考，未必靠谱</span>`;
      }
      li.innerHTML = `<span class="rnum">第${r.num}条</span><span class="rtxt">${esc(r.text)}</span>${hint}`;
      ruleList.appendChild(li);
    });

    // AI 卡
    const aiBox = $("aiCards");
    aiBox.innerHTML = "";
    game.ai_players.forEach((p) => {
      const div = document.createElement("div");
      div.className = "ai-card" + (p.alive ? "" : " dead");
      let stClass = p.alive ? "" : "bad";
      let stText = p.status;
      if (p.revealed_role === "anomaly") { stText = "异常已净化"; stClass = "bad"; }
      div.innerHTML = `
        <div class="ai-head"><span class="ai-name">${esc(p.name)}</span><span class="ai-status ${stClass}">${esc(stText)}</span></div>
        <div class="ai-sub">${esc(p.persona_short)}</div>
        <div class="ai-model">模型：${esc(p.model)} · ${p.provider}</div>`;
      aiBox.appendChild(div);
    });

    renderFeed(forceScroll);

    // 结局弹窗
    if (game.result) {
      $("endModal").classList.remove("hidden");
      $("endTitle").textContent = (game.result.win ? "【生 还】" : "【湮 灭】") + game.result.title;
      $("endText").textContent = game.result.text;
      $("endTruths").innerHTML = game.result.truths.map((t) =>
        `<li class="${t.is_true ? "true-t" : "false-t"}">第${t.num}条（${t.is_true ? "真" : "假"}）：${esc(t.text)}</li>`
      ).join("");
      $("endAnomalies").textContent = "本局潜伏的「它」： " + game.result.anomalies.join("、");
    }
  }

  function renderFeed(forceScroll) {
    const feed = $("feed");
    const nearBottom = feed.scrollHeight - feed.scrollTop - feed.clientHeight < 80;
    feed.innerHTML = "";
    game.logs.forEach((l) => {
      if (currentFilter === "story" && !(l.kind === "story" || l.kind === "event" || l.kind === "rule" || l.kind === "narration")) return;
      if (currentFilter === "chat" && !(l.kind === "chat" && l.speaker)) return;
      if (currentFilter === "vote" && !(l.kind === "vote" || (l.kind === "event" && l.text.includes("审判结果")) || l.kind === "narration")) return;
      const d = document.createElement("div");
      let cls = "msg " + l.kind;
      if (l.kind === "chat" && l.speaker && l.speaker.startsWith("你")) cls = "msg me";
      d.className = cls;
      let meta = `<span class="meta"><span>${esc(l.speaker || (l.kind === "rule" ? "【墙上守则】" : l.kind === "event" ? "结果" : ""))} <small>${l.turn}夜 ${l.time}</small></span></span>`;
      if (l.model_tag) {
        const mockCls = l.model_tag === "离线人格" || l.model_tag === "human" ? " mock" : "";
        meta = `<span class="meta"><span><span class="who">${esc(l.speaker || "夜间广播")}</span></span><span class="model-pill${mockCls}">${esc(l.model_tag)}</span></span>`;
      }
      d.innerHTML = meta + `<div class="body">${esc(l.text)}</div>`;
      feed.appendChild(d);
    });
    if (game.busy) {
      const b = document.createElement("div");
      b.className = "msg narration";
      b.innerHTML = `<div class="body">⏳ ${esc(game.busy_label || "AI 正在思考与行动，请稍候…")}</div>`;
      feed.appendChild(b);
    }
    if (forceScroll || nearBottom) feed.scrollTop = feed.scrollHeight;
    handleTtsSpeak();
  }

  function handleTtsSpeak() {
    if (!window.AndroidTTS || !game) return;
    if (ttsEnabled) {
      if (spokenGameId !== game.id) { spokenGameId = game.id; spokenCount = game.logs.length; return; }
      if (game.logs.length > spokenCount) {
        const fresh = game.logs.slice(spokenCount);
        fresh.filter((l) => l.kind === "narration" || (l.kind === "chat" && l.speaker && !l.speaker.startsWith("你")))
          .slice(-3).forEach((l) => {
            try {
              window.AndroidTTS.speak(l.kind === "chat" ? (l.speaker + "。" + l.text) : l.text);
            } catch (_) {}
          });
        spokenCount = game.logs.length;
      }
    } else {
      spokenGameId = game.id;
      spokenCount = game.logs.length;
    }
  }

  if (window.AndroidTTS) {
    const tb = $("btnTts");
    tb.classList.remove("hidden");
    tb.onclick = () => {
      ttsEnabled = !ttsEnabled;
      tb.textContent = ttsEnabled ? "语音朗读：开" : "语音朗读：关";
      tb.classList.toggle("danger", ttsEnabled);
      if (ttsEnabled) {
        if (game) { spokenGameId = game.id; spokenCount = game.logs.length; }
        try { window.AndroidTTS.speak("夜间广播语音已开启。请遵守墙上的守则。"); } catch (_) {}
      } else {
        try { window.AndroidTTS.stop(); } catch (_) {}
      }
    };
  }

  async function doAction(payload) {
    if (!game) return;
    if (game.busy) { toast("AI 正在思考中，请稍等片刻"); return; }
    try {
      game.busy = true;
      renderGame(false);
      game = await api(`/api/game/${game.id}/action`, "POST", payload);
      renderGame(true);
    } catch (e) {
      toast(e.message);
      if (game) {
        try { game = await api(`/api/game/${game.id}`); } catch (_) {}
        renderGame(false);
      }
    }
  }

  $("btnExplore").onclick = () => doAction({ type: "explore" });
  $("btnSearch").onclick = () => doAction({ type: "search" });
  $("btnEndExplore").onclick = () => doAction({ type: "end_explore" });
  $("btnSpeak").onclick = () => {
    const v = $("speakInput").value.trim();
    if (!v) return;
    $("speakInput").value = "";
    doAction({ type: "speak", text: v });
  };
  $("speakInput").addEventListener("keydown", (e) => {
    if (e.key === "Enter") $("btnSpeak").click();
  });

  document.querySelectorAll(".feed-tabs .tab").forEach((t) => {
    t.onclick = () => {
      document.querySelectorAll(".feed-tabs .tab").forEach((x) => x.classList.remove("active"));
      t.classList.add("active");
      currentFilter = t.dataset.filter;
      renderFeed(true);
    };
  });

  $("btnBackLobby").onclick = () => {
    $("gameView").classList.add("hidden");
    $("lobbyView").classList.remove("hidden");
    $("btnBackLobby").classList.add("hidden");
    refreshLobbyModelStatus();
  };
  $("btnPlayAgain").onclick = () => $("btnBackLobby").click();

  // ---------- 模型管理面板 ----------
  let modelsData = null;
  async function openModelDrawer() {
    $("modelDrawer").classList.remove("hidden");
    await refreshModels();
  }
  $("btnModelPanel").onclick = openModelDrawer;
  $("btnCloseModelDrawer").onclick = () => $("modelDrawer").classList.add("hidden");

  async function refreshModels() {
    try {
      modelsData = await api("/api/models");
      const ov = modelsData.overview;
      const isMobile = ov.runtime_mode === "android_local";
      if ($("pcCardOllama")) $("pcCardOllama").style.display = isMobile ? "none" : "";
      if ($("pcCardLlama")) $("pcCardLlama").style.display = isMobile ? "none" : "";
      if ($("mobileCardModels")) $("mobileCardModels").style.display = isMobile ? "block" : "none";
      if ($("btnBackOllama")) $("btnBackOllama").textContent = isMobile ? "恢复手机本地模型" : "恢复 Ollama 模型配置";

      if (isMobile) {
        const dls = (ov.phone_models_downloaded || []).map((d) => `${d.name}（${d.mb}MB）`).join("、") || "尚未下载模型（当前用离线人格）";
        const freeTxt = ov.phone_free_gb >= 0 ? ` · 剩余存储 ${ov.phone_free_gb}GB` : "";
        $("engineOverview").innerHTML = `<b style="color:#79d68c">当前为「手机本机离线模式」</b> · llama.cpp 原生引擎在手机本地推理（Q8_0 KV 缓存 + 前缀复用 + 内存预检）。${ov.phone_speed ? "<br>最近性能：" + esc(ov.phone_speed) : ""}<br>手机已下载模型：${esc(dls)}${freeTxt}<br><span style="color:#c5ab77">想要 NPU 加速或大模型演技？看下方「方案 C」接入 MobiInfer / PocketPal 的本机 API。</span>`;
      } else $("engineOverview").innerHTML =
        `Ollama 服务：${ov.ollama_running ? '<b style="color:#79d68c">已在线运行</b>' : '<b style="color:#e97c7c">未检测到</b>'} ` +
        `${ov.ollama_models.length ? "（已安装：" + ov.ollama_models.map(esc).join("、") + "）" : ""}<br>` +
        `llama.cpp 运行时：${ov.llama_binary ? esc(ov.llama_binary) : "尚未下载（可点下方一键自动下载）"} · 正在运行的本地模型进程端口：[${ov.running_servers.join(", ")}]`;

      const body = $("modelTableBody");
      // 防止抽屉 4 秒定时刷新在用户输入框打字时重建表格清空输入内容
      const userTypingInTable = body.contains(document.activeElement);
      if (!userTypingInTable) {
        body.innerHTML = "";
        const slotNames = {
          host: "主持人·旁白", survivor_1: "林晚·护士", survivor_2: "陈默·程序员",
          survivor_3: "老周·保安", survivor_4: "苏叶·研究生", survivor_5: "阿凯·骑手"
        };
        const downloadedSet = new Set((ov.phone_models_downloaded || []).map((d) => d.name));
        for (const [slot, sc] of Object.entries(modelsData.config.slots)) {
          const p = modelsData.probes[slot] || {};
          const tr = document.createElement("tr");
          const statusColor = p.status === "online" ? "#79d68c" : (p.status === "mock" ? "#c5ab77" : "#e9a67c");
          const provOptions = isMobile
            ? [["android_local", "手机内置引擎"], ["openai", "外部API(MobiInfer/PocketPal)"], ["mock", "离线人格"]]
            : [["ollama", "ollama"], ["llamacpp", "llamacpp"], ["openai", "openai"], ["mock", "mock"]];
          const provHtml = provOptions.map((it) => `<option value="${it[0]}" ${sc.provider === it[0] ? "selected" : ""}>${it[1]}</option>`).join("");

          let modelCell = "";
          if (isMobile && sc.provider === "android_local") {
            const opts = [];
            const curGguf = sc.gguf_file || "";
            const allGguf = Array.from(new Set([...(ov.phone_models_downloaded || []).map((d) => d.name), ...((ov.phone_model_catalog || []).map((c) => c.gguf_file)), curGguf].filter(Boolean)));
            allGguf.forEach((g) => {
              const has = downloadedSet.has(g);
              opts.push(`<option value="${esc(g)}" ${g === curGguf ? "selected" : ""} ${has ? "" : "disabled"}>${esc(g)}${has ? "" : "（未下载）"}</option>`);
            });
            modelCell = `<select data-slot="${slot}" data-field="gguf_file">${opts.join("")}</select>`;
          } else {
            modelCell = `<input data-slot="${slot}" data-field="model" value="${esc(sc.model)}" />`;
          }

          const urlCell = (isMobile && (sc.provider === "android_local" || sc.provider === "mock"))
            ? `<input data-slot="${slot}" data-field="base_url" value="${esc(sc.base_url || "")}" placeholder="手机内置引擎无需填地址" disabled style="opacity:.5;" />`
            : `<input data-slot="${slot}" data-field="base_url" value="${esc(sc.base_url || "")}" placeholder="http://127.0.0.1:8080/v1" />`;

          tr.innerHTML = `
            <td><b>${esc(slotNames[slot] || slot)}</b></td>
            <td><select data-slot="${slot}" data-field="provider">${provHtml}</select></td>
            <td>${modelCell}</td>
            <td>${urlCell}</td>
            <td><input type="password" data-slot="${slot}" data-field="api_key" value="${esc(sc.api_key || "")}" placeholder="无则留空" style="width:110px;" /></td>
            <td style="color:${statusColor}" class="probe-cell">${esc(p.detail || "")}</td>`;
          body.appendChild(tr);
        }
      }
      if (document.activeElement !== $("ollamaUrlInput")) {
        $("ollamaUrlInput").value = modelsData.config.ollama_url || "http://127.0.0.1:11434";
      }

      const tasks = Object.values(ov.tasks || {}).sort((a, b) => b.started - a.started);
      if (tasks.length) {
        const box = $("taskLogs");
        box.style.display = "block";
        const allLogs = tasks.slice(0, 2).flatMap((t) => t.log);
        box.textContent = allLogs.join("\n");
        box.scrollTop = box.scrollHeight;
      }
    } catch (e) {
      $("engineOverview").textContent = "模型接口请求失败：" + e.message;
    }
  }

  $("btnSaveModels").onclick = async () => {
    const slots = {};
    document.querySelectorAll("#modelTableBody [data-slot]").forEach((el) => {
      const s = el.dataset.slot;
      const f = el.dataset.field;
      slots[s] = slots[s] || {};
      slots[s][f] = el.value.trim();
    });
    for (const s of Object.keys(slots)) {
      if (!slots[s].base_url) delete slots[s].base_url;
      if (slots[s].gguf_file && !slots[s].model) {
        const fn = slots[s].gguf_file;
        slots[s].model = fn.endsWith(".gguf") ? fn.slice(0, -5) : fn;
      }
    }
    await api("/api/models", "PUT", { slots, ollama_url: $("ollamaUrlInput").value.trim() });
    toast("模型绑定配置已保存，立即生效！");
    await refreshModels();
    refreshLobbyModelStatus();
  };

  document.querySelectorAll("[data-setup]").forEach((b) => {
    b.onclick = async () => {
      const [provider, mode] = b.dataset.setup.split("|");
      if (mode === "full" && !confirm("完整模式会下载多个大模型权重（总计约 8~10GB），内存较小的电脑建议先选「快速双模型」。继续吗？")) return;
      const mobile = modelsData && modelsData.overview && modelsData.overview.runtime_mode === "android_local";
      await api("/api/models/setup", "POST", mobile ? { provider: "android_local", mode } : { provider, mode });
      toast("本地模型自动部署任务已在后台启动，可在下方日志查看下载进度。下载期间可先开一局玩！");
      setTimeout(refreshModels, 1500);
    };
  });

  document.querySelectorAll("[data-msetup]").forEach((b) => {
    b.onclick = async () => {
      const mode = b.dataset.msetup;
      if (mode === "full" && !confirm("全部三档包含 3B 模型（总计约 3.5GB），手机剩余存储需 ≥4GB 且内存建议 ≥8GB。继续吗？")) return;
      await api("/api/models/setup", "POST", { provider: "android_local", mode });
      toast("手机本机模型下载已启动，在下方日志查看进度；下完会自动绑定角色。");
      setTimeout(refreshModels, 1200);
    };
  });

  document.querySelectorAll("[data-mfile]").forEach((b) => {
    b.onclick = async () => {
      await api("/api/models/setup", "POST", { provider: "android_local", mode: "files", files: [b.dataset.mfile] });
      toast("已开始单独下载：" + b.dataset.mfile);
      setTimeout(refreshModels, 1200);
    };
  });

  $("btnConnectEngine").onclick = async () => {
    const btn = $("btnConnectEngine");
    btn.disabled = true;
    btn.textContent = "正在连接本机引擎…";
    try {
      const r = await api("/api/models/connect-local-engine", "POST", {
        base_url: $("engineBaseUrl").value.trim(),
        api_key: $("engineApiKey").value.trim(),
      });
      toast("已连接引擎模型「" + r.model_id + "」！" + (r.hint || "全部角色已切换到该引擎。"));
      await refreshModels();
      refreshLobbyModelStatus();
    } catch (e) {
      alert(e.message);
    } finally {
      btn.disabled = false;
      btn.textContent = "连接并接管全部角色";
    }
  };

  $("btnOfflineMode").onclick = async () => {
    await api("/api/models/offline-mode", "POST", { offline: true });
    toast("已切换为纯离线人格模式");
    await refreshModels();
  };
  $("btnBackOllama").onclick = async () => {
    const isMobile = modelsData && modelsData.overview && modelsData.overview.runtime_mode === "android_local";
    await api("/api/models/offline-mode", "POST", { offline: false, provider: isMobile ? "android_local" : "ollama" });
    toast(isMobile ? "已切换回手机本地模型（未下载模型的角色自动保持离线人格）" : "已恢复 Ollama 模型配置");
    await refreshModels();
  };

  // 抽屉打开时定时刷新下载进度
  setInterval(() => {
    if (!$("modelDrawer").classList.contains("hidden")) refreshModels();
  }, 4000);

  initLobby();
})();
