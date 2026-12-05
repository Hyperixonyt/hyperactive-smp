execute unless score @s gems matches 40.. run return run tellraw @s {text:"You need 40 gems.",color:"red"}
scoreboard players remove @s gems 40
give @s fishing_rod[custom_data={shot:"stab"},custom_name={text:"Orbital Strike: Stab Shot",color:"red",italic:false}] 1
