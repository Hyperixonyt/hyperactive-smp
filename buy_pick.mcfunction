execute unless score @s gems matches 60.. run tellraw @s {text:"You need 60 gems.",color:"red"}
execute if score @s gems matches 60.. run function hyper:give_pick
