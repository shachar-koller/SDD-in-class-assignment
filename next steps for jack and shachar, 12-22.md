# Next steps for Jack and Shachar, 12/22

The Dynamo store in `taskify/` works: 79 of 81 tasks are done, all tests pass, and every speed and availability
target was met on Shachar's laptop. Start with [`taskify/README.md`](taskify/README.md).

## Must do

- [ ] **Both: get it running.** Follow "Run it" in the README. Jack needs to make a new `.env`, because it is not in git.
- [ ] **Both: read the main classes** in this order: `Ring`, `VectorClock`, `Version`, `Coordinator`, then the rest of the
      README table. Be ready to explain each one.
- [ ] **Jack: check it against your design.** `MASTER.md` and the Dynamo paper came first, and `jack design.md` filled the gaps.
      Loki, Tempo, simulated latency and the console's load generator were left out. Say if you want any of them back.
- [ ] **Ask a classmate** to match each mechanism to its class using only the README, and time it. The target is under
      10 minutes (task T079).
- [ ] **Rehearse the demo** from the store page, using the scenario table in the README. Run `./dynamo loadtest` on the
      computer you will present from, because the results depend on the machine.

## Decide together

- [ ] **Publish the pages on GitHub?** (task T080) If yes:
  1. Merge the work into `main`, and choose "GitHub Actions" under Settings > Pages.
  2. Add the site's address, without the path, to `DYNAMO_ALLOWED_ORIGINS` in `.env`, then run `docker compose up -d`.
  3. Start "Publish console" under Actions, and check that the page can reach a local cluster. This is untested.
- [ ] **Present from a laptop or the server?** The README has steps for Tailscale, but nobody has tried them. The laptop is
      the safe choice.

## Questions to be ready for

- Why can a removed item come back after a merge, but an added item never gets lost?
- What do N=3, R=2 and W=2 mean, and what changes when R and W are both 1?
- Why do versions store a "dot" as well as a vector clock? (See "Differences from the paper" in the README.)
- What happens to a write when a home node is down, and what if the hint is lost too?
- Why does the store still work when the control container is stopped?

## Good to know

- If ports 8081 to 8088 are taken, change `NODE_PORT_PREFIX` in `.env`.
- The old versions, `AI V1` and `shachar-ai-version`, were deleted. They are still in the git history, but their Docker
  containers may still be running and using those ports.
- After a demo, press Heal, restart any killed nodes, and set R and W back to 2.
