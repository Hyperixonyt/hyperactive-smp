scoreboard players add @s money 20
scoreboard players remove @s tmp 1
execute if score @s tmp matches 1.. run function hyper:sell_gold_ingot
