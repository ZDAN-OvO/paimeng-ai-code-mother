---
name: zpaimeng
description: Use when asked to start, stop, restart, or check a local Paimeng AI Code Mother checkout, including “启动派蒙项目” and “重启派蒙后端”. Use the project CLI and report the observed service status.
metadata:
  version: "1.0.0"
---

# Run Paimeng locally

Use this skill to control the services in a local Paimeng AI Code Mother checkout. Do not use it for production releases or for changing database or application configuration.

## Choose the checkout and services

Run commands from the root of the requested Paimeng checkout. If the user gives no path, use the current Paimeng checkout. Check that the project CLI is present. On Windows, select Git Bash explicitly and verify that `uname -s` starts with `MINGW` or `MSYS`.

Run `bash scripts/paimeng start`, `stop`, `restart`, or `status` for the action the user requested. Leave off the service name to target the whole project. For a single service, append `backend` for Java, `agent` for Python, or `frontend` for Vite. For example, restart only Java with `bash scripts/paimeng restart backend`.

## Check the outcome

- After a start or restart, run `status` for the same services. Report which are healthy and give the frontend URL shown by the CLI if the frontend is ready.
- After a stop, check that `stop` succeeded and run `status` for the same services. Expect them to be unavailable. A nonzero status exit is normal here. If a port is still occupied, report the conflict. The CLI leaves shared middleware running.
- If a command fails, check the current state before reporting. Inspect a failed service with `bash scripts/paimeng logs <service> -n 50`. Run `bash scripts/paimeng doctor` for missing prerequisites. Keep credentials and raw configuration out of the reply.

If the CLI cannot identify a process on a project port, tell the user which service and port are affected. Confirm the process belongs to the requested checkout before intervening. Follow the requested action even if a different action would make the status green. A request to check status leaves all services untouched.

## Reply in the user's language

Open with what is running or stopped. Include the evidence that matters to the user. Keep partial results explicit. A health check shows that the service responds.

- “项目已启动。前端、Java 后端和 Python Agent 的健康检查都通过了。页面在 http://localhost:5173。”
- “前端已经重启，页面检查通过。可以打开 http://localhost:5173。”
- “Java 后端和 Python Agent 已停止。5173 端口仍有进程在监听，CLI 无法确认它属于这个项目，所以保留了它。”
