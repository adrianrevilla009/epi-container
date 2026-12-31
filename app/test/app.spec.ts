import { expect, test } from "@playwright/test";

/**
 * Chromium gives up on loading a page when a network interface of the computer appears or goes, which here
 * happens whenever a container does, also a moment after a test is done with it.
 */
async function whenNetworkIsStill(load: () => Promise<unknown>) {
  for (let attempt = 1; ; attempt++) {
    try {
      await load();
      return;
    } catch (error) {
      if (attempt === 5 || !String(error).includes("ERR_NETWORK_CHANGED")) throw error;
      await new Promise((done) => setTimeout(done, 500));
    }
  }
}

test("a whole run, from login to its branch", async ({ page }) => {
  const problems: string[] = [];
  page.on("pageerror", (error) => problems.push(error.message));

  await whenNetworkIsStill(() => page.goto("/#/runs"));
  await page.getByLabel("Token").fill("wrong");
  await page.getByRole("button", { name: "Log in" }).click();
  await expect(page.getByRole("alert")).toHaveText("This is not the right token.");

  const link = process.env.EPI_LOGIN!;
  await whenNetworkIsStill(() => page.goto(link));
  await expect(page.getByRole("heading", { name: "Runs" })).toBeVisible();

  await page.getByRole("link", { name: "New run" }).click();
  await page.getByLabel("Git address").fill("https://git.test/demo.git");
  await page.getByRole("button", { name: "Load the project" }).click();
  await page.getByLabel("name", { exact: true }).fill("Ada");
  await page.getByRole("button", { name: "Start" }).click();

  await expect(page.getByRole("heading", { name: "This project needs your approval" })).toBeVisible();
  await expect(page.getByRole("listitem")).toHaveText(["reach service.test"]);
  await page.getByRole("button", { name: "Approve and start" }).click();

  await expect(page.getByRole("heading", { name: "Is the greeting right?" })).toBeVisible();
  await expect(page.locator(".log")).toContainText("Hello, Ada");
  await expect(page.locator(".log")).not.toContainText("working");
  await expect(page.locator(".diff")).toContainText("+Hello, Ada");
  await page.getByRole("button", { name: "Continue" }).click();

  await expect(page.getByText("Succeeded")).toBeVisible();
  await expect(page.locator(".log")).toContainText("working 60");
  await expect(page.locator(".diff")).toContainText("+Checked");
  const download = page.waitForEvent("download");
  await page.getByRole("button", { name: "Download the kept files" }).click();
  expect((await download).suggestedFilename()).toMatch(/^demo-.*\.tar\.gz$/);
  await page.getByRole("button", { name: /^Push as epi\/greet-/ }).click();
  await expect(page.getByText(/^Pushed as/)).toBeVisible();

  await page.getByRole("link", { name: "Costs" }).click();
  await expect(page.getByRole("row", { name: new RegExp(`^demo ${process.env.EPI_RUNNER ?? "local"} 1 `) })).toBeVisible();

  await page.getByRole("link", { name: "Approvals" }).click();
  const approval = page.locator(".card", { hasText: "https://git.test/demo" });
  await approval.getByRole("button", { name: "Withdraw" }).click();
  await expect(approval).toHaveCount(0);

  await page.getByRole("button", { name: "Log out" }).click();
  await expect(page.getByRole("heading", { name: "Log in to Epi" })).toBeVisible();
  // The link worked once.
  await page.goto("about:blank");
  await whenNetworkIsStill(() => page.goto(link));
  await expect(page.getByRole("alert")).toContainText("used already");
  expect(problems).toEqual([]);
});

test("destroying a run", async ({ page }) => {
  await whenNetworkIsStill(() => page.goto("/"));
  await page.getByLabel("Token").fill(process.env.EPI_TOKEN!);
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByRole("link", { name: "New run" }).click();
  await page.getByLabel("Git address").fill("https://git.test/demo");
  await page.getByRole("button", { name: "Load the project" }).click();
  await page.getByLabel("Workflow").selectOption("long");
  await page.getByRole("button", { name: "Start" }).click();
  await page.getByRole("button", { name: "Approve and start" }).click();
  await expect(page.locator(".log")).toContainText("a long step");
  await page.getByRole("button", { name: "Destroy" }).click();
  await page.getByRole("button", { name: "Destroy it and lose its work" }).click();
  await expect(page.locator(".facts")).toContainText("Cancelled");
});

test("a project that asks for something else needs approval again", async ({ page }) => {
  await whenNetworkIsStill(() => page.goto("/"));
  await page.getByLabel("Token").fill(process.env.EPI_TOKEN!);
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByRole("link", { name: "New run" }).click();
  await page.getByLabel("Git address").fill("https://git.test/demo");
  await page.getByLabel("Branch").fill("asks-more");
  await page.getByRole("button", { name: "Load the project" }).click();
  await page.getByLabel("Workflow").selectOption("long");
  await page.getByRole("button", { name: "Start" }).click();
  // The test before this one approved the main branch.
  await expect(page.getByRole("listitem")).toHaveText(["reach second.test New", "reach service.test No longer"]);
});

test("own models and budgets", async ({ page }) => {
  await whenNetworkIsStill(() => page.goto("/"));
  await page.getByLabel("Token").fill(process.env.EPI_TOKEN!);
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByRole("link", { name: "Models" }).click();
  await page.getByRole("button", { name: "New model" }).click();
  await page.getByLabel("Name").fill("second");
  await page.getByLabel(/^Model/).fill("qwen-test:1b");
  await page.getByLabel(/^Server/).fill("http://service:9001");
  await page.getByRole("button", { name: "Save" }).click();
  const model = page.locator(".card", { has: page.getByRole("heading", { name: "second" }) });
  await model.getByRole("button", { name: "Test" }).click();
  await expect(model.getByRole("status")).toContainText("hello from the AI");
  await model.getByRole("button", { name: "Remove" }).click();
  await expect(model).toHaveCount(0);

  await page.getByRole("link", { name: "Costs" }).click();
  await page.getByRole("button", { name: "Set a budget" }).click();
  await page.getByLabel("US dollars a month").fill("900");
  await page.getByRole("button", { name: "Save" }).click();
  const budget = page.locator(".budget", { hasText: "of $900.00" });
  await expect(budget).toContainText("Only alerts");
  await expect(page.getByRole("alert")).toHaveCount(0); // the one of end-to-end.sh went away with its budget
  // The tests before this one spent more than a cent.
  await page.getByRole("button", { name: "Set a budget" }).click();
  await page.getByLabel("US dollars a month").fill("0.01");
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.getByRole("alert")).toContainText("Epi: everything has used", { timeout: 60_000 });
  await page.getByRole("button", { name: "OK" }).click();
  await expect(page.getByRole("alert")).toHaveCount(0);
  const small = page.locator(".budget", { hasText: "of $0.01" });
  await small.getByRole("button", { name: "Remove" }).click();
  await expect(small).toHaveCount(0);
});

test("how Epi is", async ({ page }) => {
  await whenNetworkIsStill(() => page.goto("/"));
  await page.getByLabel("Token").fill(process.env.EPI_TOKEN!);
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByRole("link", { name: "Health" }).click();
  for (const part of ["Database", "Network proxy", "AI route", "Hiding of secrets and personal data"]) {
    await expect(page.getByRole("row", { name: new RegExp(`^${part}.*Works`) })).toBeVisible();
  }
  // The tests before this one had runs that succeeded and one that was cancelled.
  const ended = page.getByRole("figure", { name: "How they ended" });
  await expect(ended.locator(".column")).toHaveCount(24);
  await ended.locator(".column").last().hover();
  await expect(ended.locator(".tip")).toContainText("Succeeded");
  await page.getByLabel("Last").selectOption("30 days");
  await expect(ended.locator(".column")).toHaveCount(30);
  await page.getByText("The same as a table").click();
  await expect(page.getByRole("row")).not.toHaveCount(0);
});

test("what went through the gateway", async ({ page }) => {
  await whenNetworkIsStill(() => page.goto("/"));
  await page.getByLabel("Token").fill(process.env.EPI_TOKEN!);
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByRole("link", { name: "Health" }).click();
  await page.getByRole("link", { name: "Middleware" }).click();
  await expect(page.getByRole("heading", { name: "AI requests" })).toBeVisible();
  await expect(page.locator(".chart")).toHaveCount(6);
  await expect(page.getByRole("row", { name: /^Until the first word .*\d m?s/ })).toBeVisible();
  await expect(page.getByRole("row", { name: /^unapproved\.test 0 [1-9]/ })).toBeVisible();
  await page.locator(".chart").nth(1).locator(".column").last().hover();
  await expect(page.locator(".tip")).toContainText("Median");
  await page.getByLabel("Last").selectOption("7 days");
  await expect(page.locator(".chart").first().locator(".column")).toHaveCount(7);
});

test("a trigger", async ({ page }) => {
  await whenNetworkIsStill(() => page.goto("/"));
  await page.getByLabel("Token").fill(process.env.EPI_TOKEN!);
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByRole("link", { name: "Triggers" }).click();
  await page.getByRole("button", { name: "New trigger" }).click();
  await page.getByLabel("Name").fill("nightly");
  await page.getByLabel(/^Schedule/).fill("0 3 * *");
  await page.getByLabel("Time zone").fill("Europe/Madrid");
  await page.getByLabel("Git address").fill("https://git.test/you/demo");
  await page.getByRole("button", { name: "Load the project" }).click();
  await page.getByLabel("Workflow").selectOption("long");
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.getByRole("alert")).toContainText("five parts");
  await page.getByLabel(/^Schedule/).fill("0 3 * * *");
  await page.getByRole("button", { name: "Save" }).click();
  await page.getByRole("button", { name: "Approve and save" }).click();
  const trigger = page.locator(".card", { has: page.getByRole("heading", { name: "nightly" }) });
  await expect(trigger).toContainText("0 3 * * * (Europe/Madrid)");
  await trigger.getByRole("button", { name: "Pause" }).click();
  await expect(trigger).toContainText("Paused");

  await trigger.getByRole("button", { name: "Start now" }).click();
  await expect(page.locator(".facts")).toContainText("By the trigger nightly");
  await page.getByRole("button", { name: "Destroy" }).click();
  await page.getByRole("button", { name: "Destroy it and lose its work" }).click();
  await expect(page.locator(".facts")).toContainText("Cancelled");
  await page.getByRole("link", { name: "Triggers" }).click();
  await expect(trigger.getByRole("listitem")).toContainText("Cancelled");
  await trigger.getByRole("button", { name: "Delete" }).click();
  await trigger.getByRole("button", { name: "Delete it" }).click();
  await expect(trigger).toHaveCount(0);
});

test("a workspace with a terminal and the preview of an app", async ({ page, browser }) => {
  const problems: string[] = [];
  page.on("pageerror", (error) => problems.push(error.message));
  await whenNetworkIsStill(() => page.goto("/"));
  await page.getByLabel("Token").fill(process.env.EPI_TOKEN!);
  await page.getByRole("button", { name: "Log in" }).click();
  await page.getByRole("link", { name: "Skills" }).click();
  await page.getByRole("button", { name: "New source" }).click();
  await page.getByLabel("Name").fill("team");
  await page.getByLabel("Git address").fill("https://git.test/demo.git");
  await page.getByRole("button", { name: "Save" }).click();
  const source = page.getByRole("region", { name: "team" });
  await expect(source.locator(".facts")).toContainText("1 skill");
  await source.getByText("Left out").click();
  await expect(source.getByRole("listitem")).toContainText(["skills/asks-nobody: SKILL.md has a command"]);
  await source.getByRole("button", { name: "Look for changes" }).click();
  await expect(source.getByRole("status")).toHaveText("Its skills are the newest");

  await page.getByRole("link", { name: "Configurations" }).click();
  await page.getByRole("button", { name: "New configuration" }).click();
  await page.getByLabel("Name").fill("demo-machine");
  await page.getByLabel("Git address").fill("https://git.test/demo.git");
  await page.getByLabel(/^Stop after/).fill("45");
  await page.getByText("Skills for the AI").click();
  await page.getByText("Your own: team").click();
  await page.getByLabel("team:house-style").check();
  await page.getByText("Java and Spring").click();
  await page.getByLabel("java-junit").check();
  await page.getByLabel("Search the skills").fill("cause of a bug");
  await expect(page.getByLabel("java-junit")).toHaveCount(0);
  await page.getByLabel("systematic-debugging").check();
  await expect(page.getByText("3 ticked, about")).toBeVisible();
  await page.getByRole("button", { name: "Save" }).click();

  await expect(page.locator(".facts")).toContainText("3 skills");
  await page.getByRole("button", { name: "Edit" }).click();
  await page.getByLabel("Prebuilt workspaces").check();
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.getByRole("listitem").filter({ hasText: "GIT_TOKEN_GIT_TEST" })).toBeVisible();
  await page.getByRole("button", { name: "Approve and save" }).click();
  await expect(page.getByRole("list", { name: "Prebuilt workspaces" })).toContainText("Ready", { timeout: 60_000 });
  await expect(page.getByRole("button", { name: "Prebuild now" })).toBeVisible();
  await page.getByRole("button", { name: "Check" }).click();
  await expect(page.getByText("The files are valid")).toBeVisible();
  await expect(page.getByRole("status").getByRole("listitem")).toContainText(["reach service.test"]);
  await expect(page.getByRole("button", { name: "Test the build too" })).toBeVisible();
  await page.getByRole("link", { name: "New workspace" }).click();
  await expect(page.getByLabel("Configuration")).toHaveValue("demo-machine");
  await expect(page.getByLabel("Git address")).toHaveValue("https://git.test/demo.git");
  await page.getByLabel("Name").fill("in-browser");
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.locator(".facts")).toContainText("3 skills");
  await expect(page.locator(".facts")).toContainText("Stops after 45 min");

  // Only what is changed changes, and the address can't.
  await page.getByRole("button", { name: "Edit" }).click();
  await expect(page.getByLabel("Git address")).toBeDisabled();
  await page.getByLabel(/^Stop after/).fill("50");
  await page.getByText("Skills for the AI").click();
  await page.getByLabel("java-junit").uncheck();
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.locator(".facts")).toContainText("https://git.test/demo.git");
  await expect(page.locator(".facts")).toContainText("Stops after 50 min");
  await expect(page.locator(".facts")).toContainText("2 skills");

  await page.getByRole("button", { name: "Edit" }).click();
  await page.locator("summary", { hasText: /^Tools/ }).click();
  await expect(page.getByText("Needs the secret GH_TOKEN")).toBeVisible();
  await page.getByLabel("Version of Node.js").selectOption("22");
  await expect(page.getByLabel("Node.js", { exact: true })).toBeChecked();
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.locator(".facts")).toContainText("node:22");
  await page.getByRole("button", { name: "Edit" }).click();
  await page.locator("summary", { hasText: /^Tools/ }).click();
  await page.getByLabel("Node.js", { exact: true }).uncheck();
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.locator(".facts")).not.toContainText("node:22");

  await page.getByRole("button", { name: "Secrets" }).click();
  await page.getByLabel("Secret's name").fill("MCP_TOKEN");
  await page.getByLabel("Value").fill("typed-in-the-browser");
  await page.getByRole("button", { name: "Save secret" }).click();
  await expect(page.getByRole("list", { name: "Secrets of in-browser" })).toContainText("MCP_TOKEN");
  await expect(page.getByLabel("Value")).toHaveValue("");

  await page.getByRole("button", { name: "Start" }).click(); // approved with the configuration
  await page.getByRole("link", { name: "Open" }).click();

  const screen = page.locator(".xterm-rows");
  await expect(page.locator(".xterm")).toBeVisible();
  await page.locator(".xterm").click();
  await page.keyboard.type("echo shown-$((6*7)); pwd\n");
  await expect(screen).toContainText("shown-42");
  await expect(screen).toContainText("/workspace");
  await page.keyboard.type("ls /epi/files/skills/*/skills\n");
  await expect(screen).toContainText("systematic-debugging");
  await expect(screen).toContainText("house-style");

  const machine = page.getByRole("region", { name: "Machine" });
  await expect(machine.locator(".tile").filter({ hasText: "Memory" })).toContainText(/\d%.* of \d/);
  await expect(machine.locator(".chart")).toHaveCount(3);
  await machine.getByLabel("Last").selectOption("24 hours");
  await expect(machine.locator(".chart").first().locator(".column")).toHaveCount(48);
  await expect(page.getByRole("region", { name: "Through the gateway" })).toContainText("AI requests");

  // The terminal goes on without the page.
  await whenNetworkIsStill(() => page.reload());
  await expect(screen).toContainText("shown-42");
  await page.getByRole("button", { name: "New terminal" }).click();
  await expect(screen).not.toContainText("shown-42");

  // The editor shows and saves the project's files, and notices what others do to them.
  await page.getByRole("link", { name: "Open the editor" }).click();
  await page.getByRole("treeitem", { name: "README.md" }).click();
  const code = page.locator(".monaco-editor .view-lines");
  await expect(code).toContainText("only on a git server");
  await code.click();
  await page.keyboard.press("Control+Home");
  await page.keyboard.type("Typed in the browser. ");
  await page.keyboard.press("Control+s");
  await expect(page.getByRole("button", { name: "Save" })).toBeDisabled();
  await page.getByRole("button", { name: "Terminal", exact: true }).click();
  await page.locator(".xterm").click();
  await page.keyboard.type("head -c 21 README.md; echo; echo 'Added by a program' >>README.md\n");
  await expect(screen).toContainText("Typed in the browser.");
  await expect(code).toContainText("Added by a program");
  await page.getByRole("button", { name: "Changes" }).click();
  await page.getByRole("region", { name: "Changes since the last commit" }).getByRole("button", { name: "README.md" }).click();
  await expect(page.locator(".original-in-monaco-diff-editor")).not.toContainText("Typed in the browser");
  await expect(page.locator(".modified-in-monaco-diff-editor")).toContainText("Typed in the browser");
  // What both changed is not lost.
  await page.locator(".modified-in-monaco-diff-editor .view-lines").click();
  await page.keyboard.type("mine");
  await page.locator(".xterm").click();
  await page.keyboard.type("echo theirs >README.md; echo written-$((6*7))\n");
  await expect(screen).toContainText("written-42");
  await page.getByRole("button", { name: "Save" }).click();
  await expect(page.getByText("Something else changed this file")).toBeVisible();
  await page.getByRole("button", { name: "Take the new one" }).click();
  await expect(page.locator(".modified-in-monaco-diff-editor")).toContainText("theirs");
  await page.keyboard.press("Control+p");
  await page.getByLabel("File name").fill("epiyaml");
  await expect(page.getByRole("dialog").getByRole("button").first()).toContainText("epi.yaml");
  await page.keyboard.press("Enter");
  await expect(page.getByRole("tab", { name: "epi.yaml" })).toBeVisible();
  await page.getByRole("link", { name: "Terminals and preview" }).click();

  // A small web app, whose page asks for a second answer.
  await expect(page.getByText("Nothing listens on a port yet")).toBeVisible();
  await page.locator(".xterm").click();
  await page.keyboard.type(`cat >/tmp/app <<'END'
read -r method path version
while read -r line && [ \${#line} -gt 1 ]; do :; done
printf 'HTTP/1.1 200 OK\\r\\nContent-Type: text/html\\r\\nConnection: close\\r\\n\\r\\n'
case $path in
  /data) echo "and its data" ;;
  *) echo '<h1>From the app</h1><p></p><script>fetch("/data").then(a => a.text()).then(t => document.querySelector("p").append(t))</script>' ;;
esac
END
nc -lk -p 3000 -e sh /tmp/app
`);
  const opened = page.waitForEvent("popup");
  await page.getByRole("button", { name: "Open port 3000" }).click();
  const app = await opened;
  await expect(app.getByRole("heading", { name: "From the app" })).toBeVisible();
  await expect(app.getByText("and its data")).toBeVisible();
  const address = app.url();
  expect(new URL(address).hostname).toBe("3000-in-browser.localhost");
  expect(new URL(address).search).toBe("");
  // It is a site of its own, which knows nothing of Epi.
  expect(await app.evaluate(() => [localStorage.length, document.cookie, window.opener])).toEqual([0, "", null]);
  await whenNetworkIsStill(() => app.reload());
  await expect(app.getByRole("heading", { name: "From the app" })).toBeVisible();
  const stranger = await (await browser.newContext()).newPage();
  await whenNetworkIsStill(() => stranger.goto(address));
  await expect(stranger.getByText("This preview is private")).toBeVisible();
  await stranger.context().close();
  await app.close();

  await page.getByRole("link", { name: "All workspaces" }).click();
  await page.getByRole("button", { name: "Stop" }).click();
  await page.getByRole("button", { name: "Delete" }).click({ timeout: 30_000 });
  await page.getByRole("button", { name: "Delete it and its files" }).click();
  await expect(page.getByRole("heading", { name: "in-browser" })).toHaveCount(0);

  await page.getByRole("link", { name: "Configurations" }).click();
  await page.getByRole("button", { name: "Delete" }).click();
  await page.getByRole("button", { name: "Delete it" }).click();
  await expect(page.getByRole("heading", { name: "demo-machine" })).toHaveCount(0);

  await page.getByRole("link", { name: "Secrets" }).click();
  await page.getByLabel("Secret's name").fill("SHARED_TOKEN");
  await page.getByLabel("Value").fill("for-everything");
  await page.getByRole("button", { name: "Save secret" }).click();
  await expect(page.getByRole("list", { name: "Secrets of all" })).toHaveText(/SHARED_TOKEN/);
  await page.getByRole("button", { name: "Remove" }).click();
  await expect(page.getByRole("list", { name: "Secrets of all" })).not.toContainText("SHARED_TOKEN");
  expect(problems).toEqual([]);
});
