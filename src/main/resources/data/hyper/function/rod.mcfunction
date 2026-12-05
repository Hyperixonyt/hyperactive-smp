scoreboard players set @s rodused 0
execute if items entity @s weapon.* fishing_rod[custom_data~{shot:"stab"}] run return run function hyper:aim_stab
execute if items entity @s weapon.* fishing_rod[custom_data~{shot:"nuke"}] run return run function hyper:aim_nuke
