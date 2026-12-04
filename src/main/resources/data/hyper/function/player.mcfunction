scoreboard players add @s money 0
scoreboard players add @s gems 0
scoreboard players add @s time 1
execute if score @s time matches 1200.. run scoreboard players add @s gems 1
execute if score @s time matches 1200.. run scoreboard players set @s time 0
title @s actionbar [{text:"Money: $",color:"green"},{score:{name:"@s",objective:"money"},color:"green"},{text:"   Gems: ",color:"aqua"},{score:{name:"@s",objective:"gems"},color:"aqua"}]
