execute unless score @s gems matches 150.. run return run tellraw @s {text:"You need 150 gems.",color:"red"}
scoreboard players remove @s gems 150
give @s fishing_rod[custom_data={shot:"nuke"},custom_name={text:"Orbital Strike: Nuke Shot",color:"dark_red",italic:false}] 1
