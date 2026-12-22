# multi

a world picker for minecraft 26.4.1 speedrun practice on mac. it makes a handful of worlds in the background and shows you what each one looks like from the spawn point, first person, on a wall inside the game window that looks like it belongs in the vanilla menus. click one and you drop straight into it.

## what you need

- an apple silicon mac on macos 14 or newer
- minecraft 26.4.1 with fabric loader 0.20.1 or newer (the same jar still works on 26.4)
- java 25

no fabric api needed. works with the vanilla renderer and with mcopt (the direct metal renderer).

## setup

1. run `./gradlew build`
2. copy `build/libs/multi-1.0.0.jar` into your `mods` folder
3. start the game

building needs the xcode command line tools because the wall itself is a small native metal library that gets packed into the jar.

## how to use it

- `f6` or `f7` on the title screen opens the wall. `f6` in a world leaves it and goes back to the wall (also works from the pause menu and the death screen)
- `f7` in a world is reset: it jumps to the next world you locked, or back to the wall if you locked none. on the wall it rerolls every world you did not lock
- left click plays a world
- right click or shift click locks a world so it stays queued. click again to unlock
- middle click rerolls just that one
- `enter` plays the one under the mouse, `esc` closes the wall

both keys can be changed in the normal controls menu.

## reading the wall

no text, just the game's own gui bits:

- grey frame: a world. white outline and a play arrow: the one under your mouse
- dirt with an xp bar: still generating, the bar is how far along it is
- pale green hotbar frame with a lock: locked. the eyes of ender next to the lock are its place in the queue, one eye is next up

everything comes from the game's textures, so resource packs restyle the wall too. the background is the title screen panorama and follows your gui scale, menu blur and panorama speed settings.

## picking a world

the preview you click grows to fill the window and stays up while the real world loads behind it. as soon as you can move, it follows your camera, and it fades into the game once the terrain is built and the frames are steady (4 seconds at most). attacking, using an item or opening any screen skips the wait. resetting into a locked world works the same way.

## settings

`config/multi.properties` shows up after the first launch.

- `worlds` how many previews, 1 to 16 (default 4)
- `prepare_distance` how far each world is generated before you pick it, in chunks. default is 24. 0 means just follow your render distance. the preview itself only draws out to your render distance (same as the game would), the rest is generated quietly after the previews are up. big numbers eat memory: 24 is about 2400 chunks per waiting world
- `parallel` how many worlds generate at once (default 2)
- `volume` pop sound volume, 0 to 1
- `generate_while_playing` leave this false if you want zero cost while you are in a run
- `delete_abandoned` also delete worlds you played and left
- `difficulty` peaceful, easy, normal, hard or hardcore

## good to know

- background worlds are fully frozen while you are in a world, so nothing is running behind your run
- worlds you never played get deleted. ones you played are kept unless you turn on `delete_abandoned`
- every background world is a real server sitting in memory. on an 8 gb machine keep `worlds` around 4 to 6
- previews are built with the game's own block, water and lighting code and follow your video settings: render distance, fov, brightness, clouds (off, fast, fancy), smooth lighting, biome blend, mipmaps and leaves. worlds made before you change a setting keep the old look until you reroll them
- a bigger render distance means more world to generate per preview, so the wall fills in slower
- once every preview is up, each world keeps generating a few chunks past your render distance in the background. that's what makes the whole view pop in instantly when you pick one. click a world before that finishes (a few seconds after the last preview appears) and the far edge loads in the normal way
- the preview is the real spawn spot, the mod picks it early and reuses it when you join
- this is a practice tool, it is not legal for leaderboard runs

## filtered seeds

turn this on and every world on the wall comes from a filtered seed instead of a random one. it's off by default. set `enabled=true` in `config/multi-filter.properties` (the file shows up after the first launch) and restart.

it works in two steps, both using the game's own world generation code, nothing copied or guessed:

1. a few background threads roll seeds and run the real structure code without making a world. they check where spawn lands, whether one of your spawn structures is close enough (and for villages, whether it has a blacksmith), and whether the nether has a bastion and a fortress near where your portal would come out
2. seeds that pass become wall worlds. before a world shows its preview it loads the structure, rolls the actual chest loot and looks at the actual portal blocks. if it doesn't meet your rules the world gets thrown out and the next seed takes its slot. it also double checks that the structures step 1 predicted really exist, and logs a warning if they ever don't

so a world only shows up on the wall if it really has what you asked for.

### settings

- `enabled` turn the filter on
- `spawn` which spawn structures count, any one of them is enough: `village`, `ruined_portal`, `shipwreck`, `beached_shipwreck`, `desert_temple`, `jungle_temple`, `buried_treasure`. leave it empty to only filter the nether
- `spawn_distance` how far from spawn the structure can be, in blocks (default 128)
- `village_blacksmith` village needs a blacksmith (weaponsmith) house. the village item count then only looks at the blacksmith chest
- `village_allow_abandoned` allow zombie villages
- `portal_completable` the ruined portal frame can be finished with the obsidian in its chest, and has no crying obsidian in the frame
- `portal_lighter` the portal chest has flint and steel or a fire charge
- `portal_allow_buried` allow portals deep underground
- `<type>_items` items the structure's chests need between them, like `village_items=iron_ingot:3` or `shipwreck_items=iron_ingot:3,gold_ingot:4`. empty means no item rule. defaults are 3 iron for village, shipwreck and buried treasure
- `nether` check the nether
- `bastion_distance` max distance from your nether entry to the closest part of the bastion, in nether blocks. the entry is the ruined portal divided by 8 for portal spawns, otherwise spawn divided by 8. 0 means no bastion needed
- `fortress_distance` same for the fortress

seeds that pass get a score (spawn structure distance + bastion distance + fortress distance, lower is better). the finder keeps a pool of the best ones it's found and always hands out the best first, and it keeps hunting for better ones for a minute after the pool fills up. tighten the distances if you only want really good nethers
- `bastion_types` which bastions are ok: `housing`, `stables`, `treasure`, `bridge`
- `nether_avoid_biomes` biomes you don't want at the nether entry (default `basalt_deltas`)
- `threads` how many threads roll seeds (default 3)

### good to know

- the log says how many seeds were checked, how many passed each step, and why worlds got thrown out, look for `multi filter`
- strict rules mean slower worlds. tight distances plus item rules can take a while per world, loosen them if the wall sits empty
- the seed search pauses while you're in a run, same as the background worlds (unless `generate_while_playing` is on)
- the nether part measures from spawn divided by 8, so build your portal near spawn
- like the rest of multi, this is for practice only

### seed bank

the filter can also run on its own, outside the game, and stash passing seeds in a file. the wall eats seeds from that file first, so it fills up right away instead of searching while you wait.

build it from this folder:

```
./gradlew bank -Pinstance="/path/to/your/instance/minecraft" -Pminutes=30
```

- it reads `config/multi-filter.properties` from that instance and appends to `config/multi-seeds.txt` there
- `-Pcount` stops early after that many seeds (default 100000), `-Pthreads` picks how many cores to use (default all of them)
- bank seeds are ruined portal spawns only, since village layouts are way too slow to bank. the portal frame, the chest loot, buried or not, and the bastion and fortress distances are all checked before a seed goes in
- seeds the wall has used go into `config/multi-seeds-used.txt` so they don't come back. delete both files to start over
- every bank seed still gets the normal check again when the wall loads it, so a bank made with an old config can't sneak bad worlds in
