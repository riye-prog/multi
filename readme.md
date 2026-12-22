# seedfinder

finds minecraft 26.4.1 seeds for speedrun practice. you say what you want near spawn and in the nether, it writes the seeds that have it to a file. it runs in a terminal, no game window and no mods.

this is the seed finder from [multi](https://github.com/riye-prog/multi/tree/main) as its own program. it runs the game's real world generation code, so positions, portal frames and portal chests are what you get in the actual world.

## what you need

- java 25

that's it. the first build downloads the minecraft server from mojang, it isn't included here. only tested on an apple silicon mac.

## setup

```
git clone -b seedfinder https://github.com/riye-prog/multi.git seedfinder
cd seedfinder
./gradlew installDist
```

then run it:

```
build/install/seedfinder/bin/seedfinder --minutes 30
```

or build and run in one go with `./gradlew run --args="--minutes 30"`.

the first run makes a `config.properties` with the defaults. change it and run again. stop whenever you want with ctrl+c, every seed is saved the moment it's found.

## options

- `--minutes` how long to search (default 10)
- `--count` stop after this many seeds
- `--threads` how many threads to use (default all of them)
- `--config` settings file (default `config.properties`)
- `--out` where seeds go (default `seeds.txt`). new ones are added to the end, ones already in there are skipped
- `--check` check one seed against your settings instead of searching, and show where the structures are. can be repeated
- `--stats` print where the time goes and why seeds get dropped
- `--audit` check every nth portal seed again the slow way, to be sure the shortcuts are right
- `--selftest` compare the shortcuts with the real game code on that many random seeds
- `--help` the short version of this list

## the seeds file

one seed per line, split by tabs: seed, score, spawn structure, what's in the nether.

```
-4040647952781301901	50	ruined_portal	housing bastion 42, fortress 0 from nether 1 0
```

the score is the distance to the spawn structure plus the distance to the bastion and the fortress, so lower is better. to see the best ones first:

```
sort -k2n seeds.txt | head
```

## settings

- `spawn` which spawn structures count, any one of them is enough: `village`, `ruined_portal`, `shipwreck`, `beached_shipwreck`, `desert_temple`, `jungle_temple`, `buried_treasure`. leave it empty to only look at the nether
- `spawn_distance` how far from spawn the structure can be, in blocks, 16 to 512 (default 128)
- `village_blacksmith` the village needs a blacksmith (weaponsmith) house
- `village_allow_abandoned` allow zombie villages
- `portal_completable` the portal frame can be finished with the obsidian in its chest, and has no crying obsidian in the frame
- `portal_lighter` the portal chest has flint and steel or a fire charge
- `portal_allow_buried` allow portals deep underground
- `ruined_portal_items` items the portal chest needs, like `gold_ingot:8,obsidian:2`
- `nether` check the nether at all
- `bastion_distance` max distance from where you enter the nether to the closest part of the bastion, in nether blocks. the entry is the ruined portal divided by 8 for portal spawns, otherwise spawn divided by 8. 0 means no bastion needed
- `fortress_distance` same for the fortress
- `bastion_types` which bastions are ok: `housing`, `stables`, `treasure`, `bridge`
- `nether_avoid_biomes` biomes you don't want at the nether entry (default `basalt_deltas`)

a typo in the settings stops the program and tells you what's wrong.

## good to know

- ruined portals are the fast ones, expect a lot more of them than anything else. villages are slow because the whole village has to be laid out to know if it has a blacksmith. if you pick portals and something else, half the threads go to each
- chest items are only checked for ruined portals. for other structures you know it's there and how far it is, not what's in the chests
- strict settings mean fewer seeds, loosen the distances if nothing shows up

## using the seeds in multi

the file has the same format as multi's seed bank. point it at your instance and the wall uses those seeds first:

```
build/install/seedfinder/bin/seedfinder --minutes 30 --config "/path/to/minecraft/config/multi-filter.properties" --out "/path/to/minecraft/config/multi-seeds.txt"
```

it only reads multi's settings, it never changes them. multi checks every seed again in the real world, chests included, before it shows up on the wall.
