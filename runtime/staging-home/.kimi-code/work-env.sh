# 口袋Kimi 持久环境加载脚本（官方种子，位于 $HOME/.kimi-code/work-env.sh）
# 用法：
#   1) 当前 bash 命令立即生效（跨 Bash 工具调用必做，因 Bash 工具是非交互 bash -c，不读 .bashrc）：
#        . "$HOME/.kimi-code/work-env.sh" && <你的命令>
#   2) 让重启后的引擎与后续所有 Bash 工具自动带上 $HOME/usr/bin：
#      在 $HOME/.bash_profile 追加一行（不存在才追加，严禁覆盖原文件）：
#        [ -f "$HOME/.kimi-code/work-env.sh" ] && . "$HOME/.kimi-code/work-env.sh"
#      再到「设置 → 高级设置 → 重启引擎」。引擎启动时会执行 login shell（$SHELL -l -c）探测 PATH，
#      并把读到的路径合并到引擎 PATH 末尾（$PREFIX/bin 在前，系统 node/bash 不会被覆盖）。
#      注意：Kimi Code 只合并 login shell 的 PATH，不合并 LD_LIBRARY_PATH；依赖私有 .so 的工具
#      请在 $HOME/usr/bin/<命令> 写 wrapper 脚本（export LD_LIBRARY_PATH="$HOME/usr/lib:$PREFIX/lib" 后 exec 真身）。
# 幂等：PATH / LD_LIBRARY_PATH 合并时用 node 去重，多次 source 不会叠加重复目录。

_kimibox_load_work_env() {
  [ -f "$HOME/path.json" ] || return 0
  local _node_bin="${PREFIX:-/data/data/com.kimbox/files/usr}/bin/node"
  [ -x "$_node_bin" ] || _node_bin="$(command -v node 2>/dev/null || true)"
  [ -n "$_node_bin" ] || return 0
  local _out _p _l
  _out="$("$_node_bin" -e '
    const fs = require("fs");
    try {
      const j = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
      const clean = (k) => {
        const seen = new Set(), out = [];
        for (const v of (Array.isArray(j[k]) ? j[k] : [])) {
          if (typeof v === "string" && v.startsWith("/") && !v.includes(":") && !v.includes("\n") && !seen.has(v)) {
            seen.add(v); out.push(v);
          }
        }
        return out;
      };
      const curP = (process.env.PATH || "").split(":").filter(Boolean);
      const curL = (process.env.LD_LIBRARY_PATH || "").split(":").filter(Boolean);
      process.stdout.write([...new Set([...clean("PATH"), ...curP])].join(":") + "\n" +
                           [...new Set([...curL, ...clean("LD_LIBRARY_PATH")])].join(":") + "\n");
    } catch (e) { process.exitCode = 1; }
  ' "$HOME/path.json")" || return 0
  _p="${_out%%$'\n'*}"
  _l="${_out#*$'\n'}"
  [ -n "$_p" ] && export PATH="$_p"
  [ -n "$_l" ] && export LD_LIBRARY_PATH="$_l"
}
_kimibox_load_work_env
