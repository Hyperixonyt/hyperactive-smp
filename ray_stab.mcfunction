execute unless block ~ ~ ~ #minecraft:air run return run function hyper:fire_stab
scoreboard players remove @s tmp 1
execute if score @s tmp matches ..0 run return 0
execute positioned ^ ^ ^1 run function hyper:ray_stab
