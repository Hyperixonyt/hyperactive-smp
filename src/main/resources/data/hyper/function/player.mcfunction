scoreboard players add @s money 0
scoreboard players add @s gems 0
scoreboard players add @s time 1
execute if score @s time matches 1200.. run scoreboard players add @s gems 1
execute if score @s time matches 1200.. run scoreboard players set @s time 0
execute if score @s rodused matches 1.. run function hyper:rod
