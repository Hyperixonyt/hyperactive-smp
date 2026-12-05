execute unless score @s gems matches 5.. run return run tellraw @s {text:"You need 5 gems.",color:"red"}
scoreboard players remove @s gems 5
give @s totem_of_undying 1
