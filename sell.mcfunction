execute store result score @s tmp run clear @s diamond
execute if score @s tmp matches 1.. run function hyper:sell_diamond
execute store result score @s tmp run clear @s emerald
execute if score @s tmp matches 1.. run function hyper:sell_emerald
execute store result score @s tmp run clear @s gold_ingot
execute if score @s tmp matches 1.. run function hyper:sell_gold_ingot
execute store result score @s tmp run clear @s iron_ingot
execute if score @s tmp matches 1.. run function hyper:sell_iron_ingot
execute store result score @s tmp run clear @s coal
execute if score @s tmp matches 1.. run function hyper:sell_coal
tellraw @s {text:"Sold your ores and ingots.",color:"green"}
