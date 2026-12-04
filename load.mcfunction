scoreboard objectives add money dummy
scoreboard objectives add gems dummy
scoreboard objectives add time dummy
scoreboard objectives add tmp dummy
scoreboard objectives add side dummy
scoreboard objectives modify side displayname {text:"HyperActive SMP",color:"blue",bold:true}
scoreboard objectives setdisplay sidebar side
scoreboard players set #a side 3
scoreboard players display name #a side "+1 gem per minute"
scoreboard players display numberformat #a side blank
scoreboard players set #b side 2
scoreboard players display name #b side "/gemshop"
scoreboard players display numberformat #b side blank
scoreboard players set #c side 1
scoreboard players display name #c side "/sell"
scoreboard players display numberformat #c side blank
